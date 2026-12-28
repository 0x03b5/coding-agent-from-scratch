"""基于 OpenAI 与 Anthropic 官方 Python SDK 的多协议客户端（替代手写 urllib 与 SSE 解析）。"""

from collections.abc import Callable
import json
import os
import time
from typing import Any
from urllib.parse import urlparse

import anthropic
import openai

from agent import Call, Reply, SYSTEM, TextCallback, Usage
from tools import TOOL_SPECS, ToolSpec

PROTOCOLS = ("chat", "responses", "anthropic")
DEFAULT_TIMEOUT = 120.0
DEFAULT_MAX_RETRIES = 3
DEFAULT_LOCAL_BASE_URL = "http://127.0.0.1:18354/v1"
DEFAULT_LOCAL_MODEL = "local/qwen4"
DEFAULT_LOCAL_API_KEY = "local"


class ApiClientError(RuntimeError):
    """封装官方 SDK 异常，向用户输出可读的中文错误分类。"""

    def __init__(self, category: str, message: str) -> None:
        super().__init__(message)
        self.category = category


def _first_non_empty(*values: str | None) -> str:
    for value in values:
        if value is not None:
            stripped = value.strip()
            if stripped:
                return stripped
    return ""


def normalize_base_url(protocol: str, raw_url: str) -> str:
    """按协议规范化 Base URL：Anthropic 剥离尾部 /v1/messages 或 /v1，OpenAI 剥离具体端点后缀。"""
    url = raw_url.strip().rstrip("/")
    if protocol == "anthropic":
        if url.endswith("/v1/messages"):
            url = url[: -len("/v1/messages")]
        elif url.endswith("/v1"):
            url = url[: -len("/v1")]
        return url.rstrip("/")
    for suffix in ("/chat/completions", "/responses"):
        if url.endswith(suffix):
            url = url[: -len(suffix)]
            break
    return url.rstrip("/")


def _is_loopback_url(url: str) -> bool:
    host = urlparse(url).hostname or ""
    return host in ("127.0.0.1", "localhost", "::1")


def _translate_sdk_error(exc: Exception) -> ApiClientError:
    if isinstance(exc, (openai.AuthenticationError, anthropic.AuthenticationError)):
        return ApiClientError("auth", "认证失败（401），请检查 API Key 是否有效")
    if isinstance(exc, (openai.PermissionDeniedError, anthropic.PermissionDeniedError)):
        return ApiClientError("permission", "权限不足（403），请检查账号或模型访问权限")
    if isinstance(exc, (openai.RateLimitError, anthropic.RateLimitError)):
        return ApiClientError("rate_limit", "请求频率超限（429），SDK 已自动重试仍失败，请稍后重试")
    if isinstance(exc, (openai.APITimeoutError, anthropic.APITimeoutError)):
        return ApiClientError("timeout", "模型请求超时，可尝试调大 --timeout 参数")
    if isinstance(exc, (openai.APIConnectionError, anthropic.APIConnectionError)):
        return ApiClientError("connection", f"无法连接模型服务：{exc}")
    if isinstance(exc, (openai.APIStatusError, anthropic.APIStatusError)):
        return ApiClientError("status", f"模型服务返回错误（HTTP {exc.status_code}）：{exc.message}")
    return ApiClientError("api", f"模型 SDK 调用失败：{exc}")


def _validate_calls(calls: list[Call]) -> None:
    if any(not c.id or not c.name or not isinstance(c.args, dict) for c in calls):
        raise ValueError("工具调用不完整")


class Client:
    """使用官方 OpenAI / Anthropic SDK 封装三种协议、重试、超时与 Token 用量采集。"""

    def __init__(
        self,
        protocol: str,
        base_url: str,
        model: str,
        key: str = "",
        require_tool: bool = False,
        timeout: float = DEFAULT_TIMEOUT,
        max_retries: int = DEFAULT_MAX_RETRIES,
        tool_specs: list[ToolSpec] | None = None,
        tool_provider: Callable[[], list[ToolSpec]] | None = None,
        system_prompt: str = SYSTEM,
    ) -> None:
        self.protocol = protocol
        self.base_url = base_url
        self.model = model
        self.key = key
        self.require_tool = require_tool
        self.timeout = timeout
        self.max_retries = max_retries
        self.system_prompt = system_prompt
        self._tool_specs: list[ToolSpec] | None = list(tool_specs) if tool_specs is not None else None
        self._tool_provider = tool_provider
        self._openai_client: openai.OpenAI | None = None
        self._anthropic_client: anthropic.Anthropic | None = None

    def fork(
        self,
        system_prompt: str | None = None,
        tool_specs: list[ToolSpec] | None = None,
        tool_provider: Callable[[], list[ToolSpec]] | None = None,
    ) -> "Client":
        """基于当前连接配置派生独立子客户端（用于 SubAgent 指定角色提示词与受限工具集）。"""
        return Client(
            protocol=self.protocol,
            base_url=self.base_url,
            model=self.model,
            key=self.key,
            require_tool=False,
            timeout=self.timeout,
            max_retries=self.max_retries,
            tool_specs=tool_specs,
            tool_provider=tool_provider,
            system_prompt=self.system_prompt if system_prompt is None else system_prompt,
        )

    def set_tool_specs(self, tool_specs: list[ToolSpec] | None) -> None:
        """设置静态工具定义列表（None 表示回退到内置 6 工具）。"""
        self._tool_specs = list(tool_specs) if tool_specs is not None else None

    def set_tool_provider(self, provider: Callable[[], list[ToolSpec]] | None) -> None:
        """绑定动态工具提供器（例如 PluginManager.all_tool_specs），每次请求自动包含插件工具。"""
        self._tool_provider = provider

    def active_tool_specs(self) -> list[ToolSpec]:
        if self._tool_provider is not None:
            return list(self._tool_provider())
        if self._tool_specs is not None:
            return list(self._tool_specs)
        return list(TOOL_SPECS)

    def __repr__(self) -> str:
        return (
            f"Client(protocol={self.protocol!r}, base_url={self.base_url!r}, "
            f"model={self.model!r}, key={self.key!r}, require_tool={self.require_tool!r}, "
            f"timeout={self.timeout!r}, max_retries={self.max_retries!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, Client):
            return NotImplemented
        return (
            self.protocol == other.protocol
            and self.base_url == other.base_url
            and self.model == other.model
            and self.key == other.key
            and self.require_tool == other.require_tool
            and self.timeout == other.timeout
            and self.max_retries == other.max_retries
        )

    @classmethod
    def configure(
        cls,
        protocol: str,
        local: bool,
        timeout: float = DEFAULT_TIMEOUT,
        max_retries: int = DEFAULT_MAX_RETRIES,
        base_url: str | None = None,
        model: str | None = None,
        tool_specs: list[ToolSpec] | None = None,
        tool_provider: Callable[[], list[ToolSpec]] | None = None,
    ) -> "Client":
        if local:
            # --local 模式严格隔离云端密钥：只读取 LOCAL_* 环境变量，不读取 OPENAI_API_KEY / ANTHROPIC_API_KEY。
            raw_url = _first_non_empty(base_url, os.getenv("LOCAL_BASE_URL"), DEFAULT_LOCAL_BASE_URL)
            resolved_model = _first_non_empty(model, os.getenv("LOCAL_MODEL"), DEFAULT_LOCAL_MODEL)
            resolved_key = _first_non_empty(os.getenv("LOCAL_API_KEY"), DEFAULT_LOCAL_API_KEY)
            return cls(
                protocol=protocol,
                base_url=normalize_base_url(protocol, raw_url),
                model=resolved_model,
                key=resolved_key,
                timeout=timeout,
                max_retries=max_retries,
                tool_specs=tool_specs,
                tool_provider=tool_provider,
            )
        if protocol == "anthropic":
            raw_url = _first_non_empty(
                base_url,
                os.getenv("ANTHROPIC_BASE_URL"),
                os.getenv("ANTHROPIC_MESSAGES_URL"),
                "https://api.anthropic.com",
            )
            prefix = "ANTHROPIC"
        else:
            raw_url = _first_non_empty(
                base_url,
                os.getenv("OPENAI_BASE_URL"),
                "https://api.openai.com/v1",
            )
            prefix = "OPENAI"
        resolved_model = _first_non_empty(model, os.getenv(prefix + "_MODEL"))
        resolved_key = _first_non_empty(os.getenv(prefix + "_API_KEY"))
        if not resolved_model or not resolved_key:
            raise ValueError(f"请设置 {prefix}_MODEL（或 --model）和 {prefix}_API_KEY")
        return cls(
            protocol=protocol,
            base_url=normalize_base_url(protocol, raw_url),
            model=resolved_model,
            key=resolved_key,
            timeout=timeout,
            max_retries=max_retries,
            tool_specs=tool_specs,
            tool_provider=tool_provider,
        )

    def _get_openai(self) -> openai.OpenAI:
        if self._openai_client is None:
            http_client = None
            if _is_loopback_url(self.base_url):
                # 本机回环地址绕过系统代理并禁止重定向，等价于 Stage 2 的 ProxyHandler({})。
                http_client = openai.DefaultHttpxClient(trust_env=False, follow_redirects=False)
            self._openai_client = openai.OpenAI(
                api_key=self.key or DEFAULT_LOCAL_API_KEY,
                base_url=self.base_url,
                timeout=self.timeout,
                max_retries=self.max_retries,
                http_client=http_client,
            )
        return self._openai_client

    def _get_anthropic(self) -> anthropic.Anthropic:
        if self._anthropic_client is None:
            http_client = None
            if _is_loopback_url(self.base_url):
                http_client = anthropic.DefaultHttpxClient(trust_env=False, follow_redirects=False)
            self._anthropic_client = anthropic.Anthropic(
                api_key=self.key or DEFAULT_LOCAL_API_KEY,
                base_url=self.base_url,
                timeout=self.timeout,
                max_retries=self.max_retries,
                http_client=http_client,
            )
        return self._anthropic_client

    def _should_require_tool(self, history: list[dict[str, Any]]) -> bool:
        # 工具结果在 Anthropic 中也使用 user 角色，只有字符串才是用户的新提问。
        if not self.require_tool or not history:
            return False
        last = history[-1]
        return last.get("role") == "user" and isinstance(last.get("content"), str)

    def build_params(self, history: list[dict[str, Any]]) -> dict[str, Any]:
        """构造传给官方 SDK 的请求参数字典（支持内置工具 + 插件/MCP 动态注册的自定义工具）。"""
        specs = self.active_tool_specs()
        if self.protocol == "anthropic":
            params: dict[str, Any] = {
                "model": self.model,
                "system": self.system_prompt,
                "messages": history,
                "max_tokens": 2048,
                "tools": [
                    {"name": spec.name, "description": spec.description, "input_schema": spec.schema}
                    for spec in specs
                ],
            }
            if self._should_require_tool(history):
                params["tool_choice"] = {"type": "tool", "name": "runtime_version"}
            return params

        if self.protocol == "responses":
            params = {
                "model": self.model,
                "instructions": self.system_prompt,
                "input": history,
                "store": False,
                "include": ["reasoning.encrypted_content"],
                "tools": [
                    {
                        "type": "function",
                        "name": spec.name,
                        "description": spec.description,
                        "parameters": spec.schema,
                    }
                    for spec in specs
                ],
            }
            if self._should_require_tool(history):
                params["tool_choice"] = {"type": "function", "name": "runtime_version"}
            return params

        params = {
            "model": self.model,
            "messages": [{"role": "system", "content": self.system_prompt}, *history],
            "tools": [
                {
                    "type": "function",
                    "function": {
                        "name": spec.name,
                        "description": spec.description,
                        "parameters": spec.schema,
                    },
                }
                for spec in specs
            ],
        }
        if self._should_require_tool(history):
            params["tool_choice"] = {"type": "function", "function": {"name": "runtime_version"}}
        return params

    def _complete_chat(
        self,
        history: list[dict[str, Any]],
        on_text: TextCallback | None,
        started_at: float,
    ) -> Reply:
        sdk = self._get_openai()
        params = self.build_params(history)
        if on_text is None:
            completion: Any = sdk.chat.completions.create(**params)
            duration_ms = int((time.monotonic() - started_at) * 1000)
            choice = completion.choices[0]
            message = choice.message
            text = message.content or ""
            calls: list[Call] = []
            raw_tool_calls: list[dict[str, Any]] = []
            for tc in message.tool_calls or []:
                args = json.loads(tc.function.arguments or "{}")
                calls.append(Call(tc.id, tc.function.name, args))
                raw_tool_calls.append(
                    {
                        "id": tc.id,
                        "type": "function",
                        "function": {"name": tc.function.name, "arguments": tc.function.arguments or "{}"},
                    }
                )
            if choice.finish_reason != ("tool_calls" if calls else "stop"):
                raise ValueError("Chat 回复不完整")
            _validate_calls(calls)
            assistant_msg: dict[str, Any] = {"role": "assistant", "content": text}
            if raw_tool_calls:
                assistant_msg["tool_calls"] = raw_tool_calls
            reasoning = getattr(message, "reasoning_content", None)
            if reasoning:
                assistant_msg["reasoning_content"] = reasoning
            usage = Usage()
            if completion.usage is not None:
                usage = Usage(
                    input_tokens=completion.usage.prompt_tokens or 0,
                    output_tokens=completion.usage.completion_tokens or 0,
                    total_tokens=completion.usage.total_tokens,
                )
            return Reply(text, calls, [assistant_msg], usage=usage, duration_ms=duration_ms)

        # 流式模式：打开 include_usage 让服务端在末尾附带 Token 统计。
        pending_tools: dict[int, dict[str, Any]] = {}
        text_parts: list[str] = []
        reasoning_parts: list[str] = []
        finish_reason: str | None = None
        usage = Usage()
        stream: Any = sdk.chat.completions.create(
            **params,
            stream=True,
            stream_options={"include_usage": True},
        )
        with stream:
            for chunk in stream:
                if getattr(chunk, "usage", None) is not None:
                    usage = Usage(
                        input_tokens=chunk.usage.prompt_tokens or 0,
                        output_tokens=chunk.usage.completion_tokens or 0,
                        total_tokens=chunk.usage.total_tokens,
                    )
                if not chunk.choices:
                    continue
                choice = chunk.choices[0]
                if choice.finish_reason:
                    finish_reason = choice.finish_reason
                delta = choice.delta
                if delta is None:
                    continue
                if delta.content:
                    on_text(delta.content)
                    text_parts.append(delta.content)
                reasoning_chunk = getattr(delta, "reasoning_content", None)
                if reasoning_chunk:
                    reasoning_parts.append(reasoning_chunk)
                for fragment in delta.tool_calls or []:
                    index = fragment.index if fragment.index is not None else 0
                    entry = pending_tools.setdefault(
                        index,
                        {"id": "", "type": "function", "function": {"name": "", "arguments": ""}},
                    )
                    if fragment.id:
                        entry["id"] = fragment.id
                    if fragment.function is not None:
                        if fragment.function.name:
                            entry["function"]["name"] += fragment.function.name
                        if fragment.function.arguments:
                            entry["function"]["arguments"] += fragment.function.arguments

        duration_ms = int((time.monotonic() - started_at) * 1000)
        ordered_tools = [pending_tools[i] for i in sorted(pending_tools)]
        calls = [
            Call(item["id"], item["function"]["name"], json.loads(item["function"]["arguments"] or "{}"))
            for item in ordered_tools
        ]
        if finish_reason != ("tool_calls" if calls else "stop"):
            raise ValueError("Chat 回复不完整")
        _validate_calls(calls)
        text = "".join(text_parts)
        assistant_msg = {"role": "assistant", "content": text}
        if ordered_tools:
            assistant_msg["tool_calls"] = ordered_tools
        if reasoning_parts:
            assistant_msg["reasoning_content"] = "".join(reasoning_parts)
        return Reply(text, calls, [assistant_msg], usage=usage, duration_ms=duration_ms)

    def _parse_responses_object(self, response: Any, duration_ms: int) -> Reply:
        if getattr(response, "status", None) != "completed":
            raise ValueError("Responses 回复不完整")
        calls: list[Call] = []
        text_parts: list[str] = []
        items: list[dict[str, Any]] = []
        for item in response.output or []:
            dumped = item.model_dump(exclude_none=True) if hasattr(item, "model_dump") else dict(item)
            items.append(dumped)
            item_type = dumped.get("type")
            if item_type == "function_call":
                args = json.loads(dumped.get("arguments") or "{}")
                calls.append(Call(dumped.get("call_id", ""), dumped.get("name", ""), args))
            elif item_type == "message":
                for part in dumped.get("content") or []:
                    text_parts.append(part.get("text") or part.get("refusal") or "")
        _validate_calls(calls)
        usage = Usage()
        raw_usage = getattr(response, "usage", None)
        if raw_usage is not None:
            usage = Usage(
                input_tokens=getattr(raw_usage, "input_tokens", 0) or 0,
                output_tokens=getattr(raw_usage, "output_tokens", 0) or 0,
                total_tokens=getattr(raw_usage, "total_tokens", None),
            )
        return Reply("".join(text_parts), calls, items, usage=usage, duration_ms=duration_ms)

    def _complete_responses(
        self,
        history: list[dict[str, Any]],
        on_text: TextCallback | None,
        started_at: float,
    ) -> Reply:
        sdk = self._get_openai()
        params = self.build_params(history)
        if on_text is None:
            response = sdk.responses.create(**params)
            duration_ms = int((time.monotonic() - started_at) * 1000)
            return self._parse_responses_object(response, duration_ms)

        emitted = False
        completed_response: Any = None
        stream: Any = sdk.responses.create(**params, stream=True)
        with stream:
            for event in stream:
                event_type = getattr(event, "type", "")
                if event_type in ("response.output_text.delta", "response.refusal.delta"):
                    delta_text = getattr(event, "delta", "")
                    if delta_text:
                        on_text(delta_text)
                        emitted = True
                elif event_type == "response.completed":
                    completed_response = event.response
                elif event_type in ("response.failed", "response.cancelled", "response.incomplete"):
                    raise ValueError(event_type)
        if completed_response is None:
            raise ValueError("缺少 response.completed")
        duration_ms = int((time.monotonic() - started_at) * 1000)
        reply = self._parse_responses_object(completed_response, duration_ms)
        if not emitted and reply.text:
            on_text(reply.text)
        return reply

    def _parse_anthropic_message(self, message: Any, duration_ms: int) -> Reply:
        dumped_blocks: list[dict[str, Any]] = []
        calls: list[Call] = []
        text_parts: list[str] = []
        for block in message.content or []:
            dumped = block.model_dump(exclude_none=True) if hasattr(block, "model_dump") else dict(block)
            dumped_blocks.append(dumped)
            if dumped.get("type") == "tool_use":
                calls.append(Call(dumped.get("id", ""), dumped.get("name", ""), dumped.get("input")))
            elif dumped.get("type") == "text":
                text_parts.append(dumped.get("text", ""))
        if message.stop_reason != ("tool_use" if calls else "end_turn"):
            raise ValueError("Anthropic 回复不完整")
        _validate_calls(calls)
        usage = Usage()
        raw_usage = getattr(message, "usage", None)
        if raw_usage is not None:
            usage = Usage(
                input_tokens=getattr(raw_usage, "input_tokens", 0) or 0,
                output_tokens=getattr(raw_usage, "output_tokens", 0) or 0,
            )
        assistant_item = {"role": "assistant", "content": dumped_blocks}
        return Reply("".join(text_parts), calls, [assistant_item], usage=usage, duration_ms=duration_ms)

    def _complete_anthropic(
        self,
        history: list[dict[str, Any]],
        on_text: TextCallback | None,
        started_at: float,
    ) -> Reply:
        sdk = self._get_anthropic()
        params = self.build_params(history)
        if on_text is None:
            message = sdk.messages.create(**params)
            duration_ms = int((time.monotonic() - started_at) * 1000)
            return self._parse_anthropic_message(message, duration_ms)

        # 使用官方 SDK 的流式上下文管理器，自动处理 SSE 事件拼装与最终消息归集。
        with sdk.messages.stream(**params) as stream:
            for text_chunk in stream.text_stream:
                on_text(text_chunk)
            message = stream.get_final_message()
        duration_ms = int((time.monotonic() - started_at) * 1000)
        return self._parse_anthropic_message(message, duration_ms)

    def complete(self, history: list[dict[str, Any]], on_text: TextCallback | None) -> Reply:
        started_at = time.monotonic()
        try:
            if self.protocol == "anthropic":
                return self._complete_anthropic(history, on_text, started_at)
            if self.protocol == "responses":
                return self._complete_responses(history, on_text, started_at)
            return self._complete_chat(history, on_text, started_at)
        except (openai.APIError, anthropic.APIError) as exc:
            raise _translate_sdk_error(exc) from exc
