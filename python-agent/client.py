"""第一阶段最小客户端：仅用 Python 标准库调用非流式 Anthropic Messages API。"""

import json
import os
from typing import Any
from urllib.request import BaseHandler, HTTPRedirectHandler, ProxyHandler, Request, build_opener

from agent import Call, DESCRIPTION, Reply, SCHEMA, SYSTEM

DEFAULT_ANTHROPIC_URL = "https://api.anthropic.com/v1/messages"
LOCAL_SPLASH_URL = "http://127.0.0.1:18354/v1/messages"
LOCAL_MODEL = "local/qwen4"


class NoRedirect(HTTPRedirectHandler):
    """禁止 HTTP 自动重定向，避免 API Key 随请求头转发到其他地址。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def parse_reply(data: dict[str, Any]) -> Reply:
    """将 Anthropic /v1/messages 的 JSON 响应解析为统一的 Reply 对象。"""
    blocks = data["content"]
    calls = [Call(b["id"], b["name"], b["input"]) for b in blocks if b["type"] == "tool_use"]
    expected_reason = "tool_use" if calls else "end_turn"
    stop_reason = data.get("stop_reason")
    if stop_reason != expected_reason:
        raise ValueError(f"Anthropic 回复未正常结束：stop_reason={stop_reason}")
    if any(not c.id or not c.name or not isinstance(c.args, dict) for c in calls):
        raise ValueError("工具调用不完整")
    text = "".join(b["text"] for b in blocks if b["type"] == "text")
    return Reply(text, calls, [{"role": "assistant", "content": blocks}])


class AnthropicClient:
    """非流式 Anthropic Messages HTTP 客户端，显式写出 __init__ 方便对照 Java 类。"""

    def __init__(self, url: str, model: str, key: str = "") -> None:
        self.url = url
        self.model = model
        self.key = key

    def __repr__(self) -> str:
        return f"AnthropicClient(url={self.url!r}, model={self.model!r}, key={self.key!r})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, AnthropicClient):
            return NotImplemented
        return self.url == other.url and self.model == other.model and self.key == other.key

    @classmethod
    def configure(cls, local: bool) -> "AnthropicClient":
        if local:
            return cls(LOCAL_SPLASH_URL, LOCAL_MODEL)
        url = os.getenv("ANTHROPIC_MESSAGES_URL", DEFAULT_ANTHROPIC_URL)
        model = os.getenv("ANTHROPIC_MODEL")
        key = os.getenv("ANTHROPIC_API_KEY")
        if not model or not key:
            raise ValueError("请设置 ANTHROPIC_MODEL 和 ANTHROPIC_API_KEY")
        return cls(url, model, key)

    def request_body(self, messages: list[dict[str, Any]]) -> dict[str, Any]:
        return {
            "model": self.model,
            "system": SYSTEM,
            "max_tokens": 1024,
            "messages": messages,
            "tools": [
                {
                    "name": "command",
                    "description": DESCRIPTION,
                    "input_schema": SCHEMA,
                }
            ],
        }

    def complete(self, messages: list[dict[str, Any]]) -> Reply:
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json",
            "anthropic-version": "2023-06-01",
        }
        if self.key:
            headers["x-api-key"] = self.key
        payload = json.dumps(self.request_body(messages)).encode("utf-8")
        request = Request(self.url, payload, headers)
        handlers: list[BaseHandler] = [NoRedirect()]
        if request.host and request.host.startswith("127.0.0.1:"):
            # 本机回环地址绕过系统代理，确保能直连本机 Splash 或测试服务。
            handlers.append(ProxyHandler({}))
        # with 类似 Java 的 try-with-resources，退出代码块时自动关闭网络连接。
        with build_opener(*handlers).open(request, timeout=120) as response:
            data = json.load(response)
        return parse_reply(data)
