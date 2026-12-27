"""三种协议共用 HTTP 和 SSE 传输，流式响应先还原为完整消息再执行工具。"""

from collections.abc import Iterable, Iterator
import json
import os
from typing import Any
from urllib.request import BaseHandler, HTTPRedirectHandler, ProxyHandler, Request, build_opener

from agent import Call, Reply, SYSTEM, TextCallback
from tools import TOOL_SPECS

PATHS = {"chat": "chat/completions", "responses": "responses", "anthropic": "messages"}


class NoRedirect(HTTPRedirectHandler):
    """禁止 HTTP 自动重定向，避免认证头被转发到不可信地址。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def events(response: Iterable[bytes]) -> Iterator[dict[str, Any]]:
    # yield 每次只交出一个完整事件，调用方无需等待整个 HTTP 响应。
    lines: list[str] = []
    for raw in response:
        line = raw.decode("utf-8").rstrip("\r\n")
        if line.startswith("data:"):
            lines.append(line[5:].lstrip())
        elif not line and lines:
            data = "\n".join(lines)
            lines.clear()
            if data == "[DONE]":
                return
            event = json.loads(data)
            if not isinstance(event, dict) or event.get("error") or event.get("type") == "error":
                raise ValueError("模型流返回错误")
            yield event
    raise ValueError("流在完成事件前断开")


def chat_stream(stream: Iterable[dict[str, Any]], emit: TextCallback) -> dict[str, Any]:
    pending: dict[int, dict[str, Any]] = {}
    text: list[str] = []
    reasoning: list[str] = []
    reason: str | None = None
    for event in stream:
        if not event.get("choices"):  # usage 事件
            continue
        choice = event["choices"][0]
        reason = choice.get("finish_reason") or reason
        delta = choice.get("delta") or {}
        part = delta.get("content")
        if part:
            emit(part)
            text.append(part)
        if delta.get("reasoning_content"):
            reasoning.append(delta["reasoning_content"])
        # 参数片段可能交错，按工具索引分别拼接。
        for fragment in delta.get("tool_calls") or []:
            index = fragment.get("index", 0)
            call = pending.setdefault(
                index,
                {"type": "function", "function": {"name": "", "arguments": ""}},
            )
            if fragment.get("id"):
                call["id"] = fragment["id"]
            func = fragment.get("function") or {}
            for field in ("name", "arguments"):
                call["function"][field] += func.get(field) or ""
    msg: dict[str, Any] = {"role": "assistant", "content": "".join(text)}
    if pending:
        msg["tool_calls"] = [pending[i] for i in sorted(pending)]
    if reasoning:
        msg["reasoning_content"] = "".join(reasoning)
    return {"choices": [{"finish_reason": reason, "message": msg}]}


def responses_stream(stream: Iterable[dict[str, Any]], emit: TextCallback) -> dict[str, Any]:
    emitted = False
    for event in stream:
        match event["type"]:
            case "response.output_text.delta" | "response.refusal.delta":
                emit(event["delta"])
                emitted = True
            case "response.completed":
                # 最终 output 已含完整 function_call，不能再拼一次参数增量。
                response = event["response"]
                if not emitted:
                    for item in response["output"]:
                        if item["type"] == "message":
                            for part in item["content"]:
                                emit(part.get("text") or part.get("refusal", ""))
                return response
            case "response.failed" | "response.cancelled" | "response.incomplete":
                raise ValueError(event["type"])
    raise ValueError("缺少 response.completed")


def anthropic_stream(stream: Iterable[dict[str, Any]], emit: TextCallback) -> dict[str, Any]:
    blocks: list[dict[str, Any]] = []
    block: dict[str, Any] | None = None
    reason: str | None = None
    fields = {
        "text_delta": "text",
        "input_json_delta": "partial_json",
        "thinking_delta": "thinking",
        "signature_delta": "signature",
    }
    for event in stream:
        kind = event["type"]
        if kind.startswith("content_block_") and event["index"] != len(blocks):
            raise ValueError("内容块顺序错误")
        if kind == "content_block_start":
            if block is not None:
                raise ValueError("上一内容块未结束")
            block = event["content_block"]
            if block.get("text"):
                emit(block["text"])
        elif kind == "content_block_delta":
            if block is None:
                raise ValueError("内容块尚未开始")
            delta = event["delta"]
            key = fields.get(delta["type"])
            if key:
                block[key] = block.get(key, "") + delta[key]
                if key == "text":
                    emit(delta[key])
        elif kind == "content_block_stop":
            if block is None:
                raise ValueError("内容块尚未开始")
            raw = block.pop("partial_json", "")
            if raw:
                block["input"] = json.loads(raw)
            blocks.append(block)
            block = None
        elif kind == "message_delta":
            reason = event["delta"]["stop_reason"]
        elif kind == "message_stop" and block is None:
            return {"content": blocks, "stop_reason": reason}
    raise ValueError("缺少 message_stop")


def parse(protocol: str, data: dict[str, Any]) -> Reply:
    if protocol == "chat":
        choice = data["choices"][0]
        msg = choice["message"]
        calls: list[Call] = []
        for item in msg.get("tool_calls") or []:
            function = item["function"]
            calls.append(Call(item["id"], function["name"], json.loads(function["arguments"] or "{}")))
        if choice.get("finish_reason") != ("tool_calls" if calls else "stop"):
            raise ValueError("Chat 回复不完整")
        reply = Reply(msg.get("content") or "", calls, [msg])
    elif protocol == "responses":
        if data.get("status") != "completed":
            raise ValueError("Responses 回复不完整")
        items = data["output"]
        calls = []
        text = ""
        for item in items:
            if item["type"] == "function_call":
                calls.append(Call(item["call_id"], item["name"], json.loads(item["arguments"] or "{}")))
            elif item["type"] == "message":
                for part in item["content"]:
                    text += part.get("text") or part.get("refusal", "")
        reply = Reply(text, calls, items)
    else:
        blocks = data["content"]
        calls = [Call(b["id"], b["name"], b["input"]) for b in blocks if b["type"] == "tool_use"]
        if data.get("stop_reason") != ("tool_use" if calls else "end_turn"):
            raise ValueError("Anthropic 回复不完整")
        text = "".join(b["text"] for b in blocks if b["type"] == "text")
        reply = Reply(text, calls, [{"role": "assistant", "content": blocks}])
    if any(not c.id or not c.name or not isinstance(c.args, dict) for c in calls):
        raise ValueError("工具调用不完整")
    return reply


class Client:
    """封装三种大模型协议的 HTTP 请求与流式解析。"""

    def __init__(
        self,
        protocol: str,
        url: str,
        model: str,
        key: str = "",
        require_tool: bool = False,
    ):
        self.protocol = protocol
        self.url = url
        self.model = model
        self.key = key
        self.require_tool = require_tool

    def __repr__(self) -> str:
        return (
            f"Client(protocol={self.protocol!r}, url={self.url!r}, "
            f"model={self.model!r}, key={self.key!r}, require_tool={self.require_tool!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, Client):
            return NotImplemented
        return (
            self.protocol == other.protocol
            and self.url == other.url
            and self.model == other.model
            and self.key == other.key
            and self.require_tool == other.require_tool
        )

    @classmethod
    def configure(cls, protocol: str, local: bool) -> "Client":
        if local:
            return cls(protocol, "http://127.0.0.1:18354/v1/" + PATHS[protocol], "local/qwen4")
        if protocol == "anthropic":
            url = os.getenv("ANTHROPIC_MESSAGES_URL", "https://api.anthropic.com/v1/messages")
            prefix = "ANTHROPIC"
        else:
            base_url = os.getenv("OPENAI_BASE_URL", "https://api.openai.com/v1").rstrip("/")
            url = base_url + "/" + PATHS[protocol]
            prefix = "OPENAI"
        model = os.getenv(prefix + "_MODEL")
        key = os.getenv(prefix + "_API_KEY")
        if not model or not key:
            raise ValueError(f"请设置 {prefix}_MODEL 和 {prefix}_API_KEY")
        return cls(protocol, url, model, key)

    def request_body(self, history: list[dict[str, Any]], stream: bool) -> dict[str, Any]:
        body: dict[str, Any] = {"model": self.model, "stream": stream}
        if self.protocol == "anthropic":
            body["system"] = SYSTEM
            body["messages"] = history
            body["max_tokens"] = 2048
            body["tools"] = [
                {"name": spec.name, "description": spec.description, "input_schema": spec.schema}
                for spec in TOOL_SPECS
            ]
        elif self.protocol == "responses":
            body["instructions"] = SYSTEM
            body["input"] = history
            body["store"] = False
            body["include"] = ["reasoning.encrypted_content"]
            body["tools"] = [
                {
                    "type": "function",
                    "name": spec.name,
                    "description": spec.description,
                    "parameters": spec.schema,
                }
                for spec in TOOL_SPECS
            ]
        else:
            body["messages"] = [{"role": "system", "content": SYSTEM}, *history]
            body["tools"] = [
                {
                    "type": "function",
                    "function": {
                        "name": spec.name,
                        "description": spec.description,
                        "parameters": spec.schema,
                    },
                }
                for spec in TOOL_SPECS
            ]
        # 工具结果在 Anthropic 中也使用 user 角色，只有字符串才是用户的新提问。
        last = history[-1]
        if self.require_tool and last.get("role") == "user" and isinstance(last.get("content"), str):
            tool_choices: dict[str, dict[str, Any]] = {
                "chat": {"type": "function", "function": {"name": "runtime_version"}},
                "responses": {"type": "function", "name": "runtime_version"},
                "anthropic": {"type": "tool", "name": "runtime_version"},
            }
            body["tool_choice"] = tool_choices[self.protocol]
        return body

    def complete(self, history: list[dict[str, Any]], on_text: TextCallback | None) -> Reply:
        streaming = on_text is not None
        headers = {
            "Content-Type": "application/json",
            "Accept": "text/event-stream" if streaming else "application/json",
        }
        if self.protocol == "anthropic":
            headers["anthropic-version"] = "2023-06-01"
            if self.key:
                headers["x-api-key"] = self.key
        elif self.key:
            headers["Authorization"] = "Bearer " + self.key
        payload = json.dumps(self.request_body(history, streaming)).encode("utf-8")
        request = Request(self.url, payload, headers)
        handlers: list[BaseHandler] = [NoRedirect()]
        if request.host and request.host.startswith("127.0.0.1:"):
            handlers.append(ProxyHandler({}))
        with build_opener(*handlers).open(request, timeout=120) as response:
            if on_text is not None:
                readers = {
                    "chat": chat_stream,
                    "responses": responses_stream,
                    "anthropic": anthropic_stream,
                }
                data = readers[self.protocol](events(response), on_text)
            else:
                data = json.load(response)
            return parse(self.protocol, data)
