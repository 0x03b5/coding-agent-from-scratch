"""Stage 7 标准 ACP（Agent Client Protocol）v1 服务器：基于 stdio 换行分隔 JSON-RPC 2.0 双向通信。"""

from collections.abc import Callable
import json
from pathlib import Path
import sys
import threading
import time
from typing import Any, TextIO

from agent import (
    Agent,
    AuditLogger,
    CompleteFn,
    MaxStepsError,
    TurnCancelledError,
)
from client import Client
from events import AgentEvent, EVENT_TOOL_AFTER, EVENT_TOOL_BEFORE, EventBus
from hooks import HookRegistry, load_and_register_shell_hooks
from mcp import DEFAULT_MCP_TIMEOUT_SECONDS, McpManager, McpServerConfig
from plugins import ConsoleTracerPlugin, PluginManager, register_default_plugins
from session import (
    DEFAULT_MAX_CONTEXT_TOKENS,
    SessionRecord,
    SessionStore,
    utc_now_iso,
    validate_session_id,
)
from subagent import DEFAULT_MAX_CONCURRENCY, SubAgentPlugin, SubAgentRunner, TaskScheduler
from tools import (
    ApprovalRequest,
    DECISION_ALLOW_ONCE,
    DECISION_ALLOW_SESSION,
    DECISION_DENY,
    RISK_EXEC,
    RISK_READ_ONLY,
    RISK_WRITE,
    resolve_workspace_root,
)

# ACP v1 协议与 Agent 元数据常量（与 Java / Go / TypeScript 模块保持一致）。
ACP_PROTOCOL_VERSION = 1
ACP_AGENT_NAME = "python-agent"
ACP_AGENT_TITLE = "Python Coding Agent"
ACP_AGENT_VERSION = "0.7.0"

# 标准 JSON-RPC 2.0 错误码。
JSONRPC_PARSE_ERROR = -32700
JSONRPC_INVALID_REQUEST = -32600
JSONRPC_METHOD_NOT_FOUND = -32601
JSONRPC_INVALID_PARAMS = -32602
JSONRPC_INTERNAL_ERROR = -32603

# ACP session/prompt stopReason 常量。
STOP_REASON_END_TURN = "end_turn"
STOP_REASON_CANCELLED = "cancelled"
STOP_REASON_MAX_TURN_REQUESTS = "max_turn_requests"

# ACP session/request_permission 选项 ID。
OPTION_ALLOW_ONCE = "allow_once"
OPTION_ALLOW_ALWAYS = "allow_always"
OPTION_REJECT_ONCE = "reject_once"

DEFAULT_PERMISSION_TIMEOUT_SECONDS = 300.0
_MAX_TITLE_CHARS = 60

# 类似 Java 的 BiFunction<PluginManager, Path, ClientBundle>，用于为每个 ACP 会话构造独立模型调用器。
SessionCompleteFactory = Callable[[PluginManager, Path], tuple[CompleteFn, Client | None, str]]


class _JsonRpcError(Exception):
    """内部 JSON-RPC 错误封装，携带标准错误码与可读错误信息。"""

    def __init__(self, code: int, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


def map_tool_kind(tool_name: str, risk: str = "") -> str:
    """将内置或插件工具映射为 ACP 规范的 tool kind（read / edit / execute / other）。"""
    if tool_name in ("read_file", "list_files", "runtime_version"):
        return "read"
    if tool_name in ("write_file", "edit_file"):
        return "edit"
    if tool_name == "shell":
        return "execute"
    if risk == RISK_READ_ONLY:
        return "read"
    if risk == RISK_WRITE:
        return "edit"
    if risk == RISK_EXEC:
        return "execute"
    return "other"


def _make_session_title(text: str, fallback: str = "") -> str:
    cleaned = " ".join(text.strip().split())
    if not cleaned:
        return fallback
    if len(cleaned) <= _MAX_TITLE_CHARS:
        return cleaned
    return cleaned[: _MAX_TITLE_CHARS - 3] + "..."


def _extract_first_user_title(history: list[dict[str, Any]], fallback: str) -> str:
    for item in history:
        if item.get("role") == "user" and isinstance(item.get("content"), str):
            title = _make_session_title(item["content"])
            if title:
                return title
    return fallback


def extract_prompt_text(raw_prompt: Any) -> str:
    """将 ACP session/prompt 的内容块数组（或兼容纯字符串）拼接为传给 Agent 的提问文本。"""
    if isinstance(raw_prompt, str):
        text = raw_prompt.strip()
        if not text:
            raise ValueError("prompt 不能为空")
        return text
    if not isinstance(raw_prompt, list):
        raise ValueError("prompt 必须是内容块数组或非空字符串")

    parts: list[str] = []
    for block in raw_prompt:
        if isinstance(block, str):
            if block.strip():
                parts.append(block)
            continue
        if not isinstance(block, dict):
            continue
        block_type = str(block.get("type", "")).strip()
        if block_type == "text" and isinstance(block.get("text"), str):
            parts.append(block["text"])
        elif block_type == "resource":
            resource = block.get("resource")
            if isinstance(resource, dict):
                uri = str(resource.get("uri", "")).strip()
                res_text = resource.get("text")
                if isinstance(res_text, str):
                    if uri:
                        parts.append(f"[Resource: {uri}]\n{res_text}")
                    else:
                        parts.append(res_text)
                elif uri:
                    parts.append(f"[Resource: {uri}]")
        elif block_type == "resource_link":
            uri = str(block.get("uri", "")).strip()
            name = str(block.get("name", "")).strip()
            if uri:
                label = f"{name} ({uri})" if name and name != uri else uri
                parts.append(f"[Resource: {label}]")
        elif isinstance(block.get("text"), str):
            parts.append(block["text"])

    combined = "\n\n".join(part for part in parts if part.strip()).strip()
    if not combined:
        raise ValueError("prompt 不包含有效文本内容")
    return combined


def extract_replay_chunks(history: list[dict[str, Any]]) -> list[tuple[str, str]]:
    """从三协议通用的 SessionRecord.history 提取可回放的 (sessionUpdate, text) 列表。"""
    chunks: list[tuple[str, str]] = []
    for item in history:
        if not isinstance(item, dict):
            continue
        role = item.get("role")
        item_type = item.get("type")
        content = item.get("content")

        if role == "user" and isinstance(content, str):
            if content.strip():
                chunks.append(("user_message_chunk", content))
        elif role == "assistant":
            if isinstance(content, str):
                if content.strip():
                    chunks.append(("agent_message_chunk", content))
            elif isinstance(content, list):
                text_parts: list[str] = []
                for block in content:
                    if isinstance(block, dict) and block.get("type") == "text":
                        piece = block.get("text")
                        if isinstance(piece, str) and piece:
                            text_parts.append(piece)
                joined = "".join(text_parts)
                if joined.strip():
                    chunks.append(("agent_message_chunk", joined))
        elif item_type == "message":
            text_parts = []
            for part in item.get("content") or []:
                if isinstance(part, dict):
                    piece = part.get("text") or part.get("refusal") or ""
                    if isinstance(piece, str) and piece:
                        text_parts.append(piece)
            joined = "".join(text_parts)
            if joined.strip():
                chunks.append(("agent_message_chunk", joined))
    return chunks


def _parse_env_field(raw_env: Any) -> dict[str, str]:
    """兼容 ACP 数组格式 [{name, value}] 与 mcp.json 字典格式 {K: V}。"""
    if raw_env is None:
        return {}
    if isinstance(raw_env, dict):
        return {str(k): str(v) for k, v in raw_env.items()}
    if isinstance(raw_env, list):
        env_map: dict[str, str] = {}
        for item in raw_env:
            if isinstance(item, dict) and item.get("name"):
                env_map[str(item["name"])] = str(item.get("value", ""))
        return env_map
    raise ValueError("MCP 服务器 env 字段格式无效")


def parse_acp_mcp_servers(raw_servers: Any) -> list[McpServerConfig]:
    """解析 session/new 或 session/load 参数中的 mcpServers（支持 ACP 数组格式与对象字典格式）。"""
    if raw_servers is None:
        return []
    configs: list[McpServerConfig] = []

    if isinstance(raw_servers, list):
        for index, entry in enumerate(raw_servers):
            if not isinstance(entry, dict):
                raise ValueError(f"mcpServers[{index}] 必须是对象")
            server_type = str(entry.get("type", "stdio")).strip().lower()
            command = str(entry.get("command", "")).strip()
            if server_type not in ("", "stdio") and not command:
                # 跳过当前传输不支持的远端 HTTP/SSE 类型条目。
                continue
            name = str(entry.get("name", "")).strip() or f"acp-mcp-{index + 1}"
            raw_args = entry.get("args", [])
            if raw_args is None:
                raw_args = []
            if not isinstance(raw_args, list):
                raise ValueError(f"MCP 服务器 {name!r} 的 args 必须是数组")
            env_map = _parse_env_field(entry.get("env"))
            timeout = entry.get("timeout_seconds", DEFAULT_MCP_TIMEOUT_SECONDS)
            configs.append(
                McpServerConfig(
                    name=name,
                    command=command,
                    args=[str(arg) for arg in raw_args],
                    env=env_map,
                    timeout_seconds=timeout,
                )
            )
        return configs

    if isinstance(raw_servers, dict):
        for server_name, entry in raw_servers.items():
            if not isinstance(entry, dict):
                raise ValueError(f"MCP 服务器 {server_name!r} 的配置必须是对象")
            raw_args = entry.get("args", [])
            if raw_args is None:
                raw_args = []
            if not isinstance(raw_args, list):
                raise ValueError(f"MCP 服务器 {server_name!r} 的 args 必须是数组")
            env_map = _parse_env_field(entry.get("env"))
            timeout = entry.get("timeout_seconds", DEFAULT_MCP_TIMEOUT_SECONDS)
            configs.append(
                McpServerConfig(
                    name=str(server_name),
                    command=str(entry.get("command", "")),
                    args=[str(arg) for arg in raw_args],
                    env=env_map,
                    timeout_seconds=timeout,
                )
            )
        return configs

    raise ValueError("mcpServers 必须是数组或对象")


class AcpSession:
    """单个活跃 ACP 会话上下文（显式 __init__/__repr__/__eq__，对应 Java 的 AcpSession）。"""

    def __init__(
        self,
        session_id: str,
        cwd: Path,
        agent: Agent,
        session_store: SessionStore,
        mcp_manager: McpManager,
        title: str = "",
        created_at: str = "",
        updated_at: str = "",
        unsubscribe_events: Callable[[], None] | None = None,
    ) -> None:
        self.session_id = session_id
        self.cwd = cwd
        self.agent = agent
        self.session_store = session_store
        self.mcp_manager = mcp_manager
        self.title = title
        self.created_at = created_at or agent.created_at or utc_now_iso()
        self.updated_at = updated_at or agent.updated_at or self.created_at
        self._unsubscribe_events = unsubscribe_events
        # 保护当前会话的并发轮次状态、取消信号与关闭状态（类似 Java ReentrantLock）。
        self._lock = threading.Lock()
        self._in_flight = False
        self._closed = False
        self._active_thread: threading.Thread | None = None
        self.cancel_event = threading.Event()

    def begin_turn(self) -> threading.Event:
        """原子标记本会话进入执行中状态，并返回本轮专用的 cancel_event。"""
        with self._lock:
            if self._closed:
                raise _JsonRpcError(JSONRPC_INVALID_PARAMS, f"会话已关闭：{self.session_id}")
            if self._in_flight:
                raise _JsonRpcError(JSONRPC_INVALID_PARAMS, f"会话已有进行中的 prompt：{self.session_id}")
            self._in_flight = True
            self.cancel_event = threading.Event()
            return self.cancel_event

    def set_active_thread(self, worker: threading.Thread) -> None:
        with self._lock:
            self._active_thread = worker

    def finish_turn(self) -> None:
        with self._lock:
            self._in_flight = False
            self._active_thread = None

    def cancel(self) -> None:
        """触发取消标志（可被 reader 线程随时安全调用，不阻塞）。"""
        with self._lock:
            self.cancel_event.set()

    def close(self, join_timeout: float = 2.0) -> None:
        """幂等关闭会话：取消进行中轮次、等待工作线程退出、取消事件订阅并关闭 MCP 子进程。"""
        with self._lock:
            if self._closed:
                return
            self._closed = True
            self.cancel_event.set()
            worker = self._active_thread
            unsubscribe = self._unsubscribe_events
            self._unsubscribe_events = None
        if worker is not None and worker is not threading.current_thread() and worker.is_alive():
            worker.join(timeout=join_timeout)
        if unsubscribe is not None:
            try:
                unsubscribe()
            except Exception:  # noqa: BLE001
                pass
        self.mcp_manager.close_all()

    def to_summary_dict(self) -> dict[str, Any]:
        display_title = self.title or _extract_first_user_title(self.agent.history, self.session_id)
        return {
            "sessionId": self.session_id,
            "cwd": str(self.cwd),
            "title": display_title,
            "updatedAt": self.updated_at or self.agent.updated_at,
        }

    def __repr__(self) -> str:
        return (
            f"AcpSession(session_id={self.session_id!r}, cwd={str(self.cwd)!r}, "
            f"title={self.title!r}, updated_at={self.updated_at!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, AcpSession):
            return NotImplemented
        return (
            self.session_id == other.session_id
            and self.cwd == other.cwd
            and self.title == other.title
            and self.created_at == other.created_at
            and self.updated_at == other.updated_at
        )


class AcpServer:
    """标准 ACP v1 stdio JSON-RPC 2.0 双向服务器（对应 Java AcpServer + 读循环/写锁/待决响应表）。"""

    def __init__(
        self,
        input_stream: TextIO,
        output_stream: TextIO,
        protocol: str = "chat",
        default_workspace: str | Path = ".",
        complete: CompleteFn | None = None,
        complete_factory: SessionCompleteFactory | None = None,
        model: str = "",
        session_dir: str | Path | None = None,
        auto_approve: bool = False,
        audit_logger: AuditLogger | None = None,
        max_context_tokens: int = DEFAULT_MAX_CONTEXT_TOKENS,
        max_concurrency: int = DEFAULT_MAX_CONCURRENCY,
        no_default_plugins: bool = False,
        trace_events: bool = False,
        hooks_path: str | None = None,
        mcp_config_path: str | None = None,
        permission_timeout_seconds: float = DEFAULT_PERMISSION_TIMEOUT_SECONDS,
        log_stream: TextIO | None = None,
    ) -> None:
        if complete is None and complete_factory is None:
            raise ValueError("必须提供 complete 或 complete_factory")
        if permission_timeout_seconds <= 0:
            raise ValueError("permission_timeout_seconds 必须大于 0")
        self._input = input_stream
        self._output = output_stream
        self._log_stream = log_stream if log_stream is not None else sys.stderr
        self.protocol = protocol
        self.default_workspace = resolve_workspace_root(default_workspace)
        self._complete = complete
        self._complete_factory = complete_factory
        self.model = model
        self.session_dir = Path(session_dir).resolve() if session_dir else None
        self.auto_approve = bool(auto_approve)
        self.audit_logger = audit_logger
        self.max_context_tokens = max_context_tokens
        self.max_concurrency = max_concurrency
        self.no_default_plugins = bool(no_default_plugins)
        self.trace_events = bool(trace_events)
        self.hooks_path = hooks_path or None
        self.mcp_config_path = mcp_config_path or None
        self.permission_timeout_seconds = float(permission_timeout_seconds)

        # 写锁串行化所有发往 stdout 的单行 JSON-RPC 2.0 帧，防止多线程交错写入破坏 JSON 帧。
        self._write_lock = threading.Lock()
        # 管理所有活跃 ACP 会话。
        self._sessions_lock = threading.Lock()
        self._sessions: dict[str, AcpSession] = {}
        # 双向 RPC 等待表：Agent 主动发出 session/request_permission 后在此等待 Client 回包。
        self._pending_cond = threading.Condition()
        self._next_outgoing_id = 1
        self._pending_ids: set[int | str] = set()
        self._pending_responses: dict[int | str, dict[str, Any]] = {}
        self._eof = False
        self._closed = False
        self._worker_threads: set[threading.Thread] = set()

    def _log(self, message: str) -> None:
        """所有诊断日志严格写往 stderr，绝不污染 stdout JSON-RPC 帧流。"""
        try:
            print(f"[acp] {message}", file=self._log_stream, flush=True)
        except OSError:
            pass

    def _send_json(self, payload: dict[str, Any]) -> None:
        encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n"
        with self._write_lock:
            self._output.write(encoded)
            self._output.flush()

    def _send_result(self, req_id: Any, result: dict[str, Any]) -> None:
        self._send_json({"jsonrpc": "2.0", "id": req_id, "result": result})

    def _send_error(self, req_id: Any, code: int, message: str) -> None:
        self._send_json({"jsonrpc": "2.0", "id": req_id, "error": {"code": code, "message": message}})

    def _send_notification(self, method: str, params: dict[str, Any]) -> None:
        self._send_json({"jsonrpc": "2.0", "method": method, "params": params})

    def _send_session_update(self, session_id: str, update: dict[str, Any]) -> None:
        self._send_notification("session/update", {"sessionId": session_id, "update": update})

    def _resolve_cwd(self, raw_cwd: Any) -> Path:
        if raw_cwd is None or (isinstance(raw_cwd, str) and not raw_cwd.strip()):
            return self.default_workspace
        if not isinstance(raw_cwd, str):
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, "cwd 必须是字符串")
        candidate = Path(raw_cwd).expanduser().resolve()
        if not candidate.exists() or not candidate.is_dir():
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, f"cwd 不是有效目录：{raw_cwd}")
        return candidate

    def _session_store_for(self, cwd: Path) -> SessionStore:
        if self.session_dir is not None:
            return SessionStore(self.session_dir)
        return SessionStore(cwd / ".agent" / "sessions")

    def _request_permission_from_client(
        self,
        session: AcpSession,
        request: ApprovalRequest,
        cancel_event: threading.Event,
    ) -> str:
        """向 Client 发出双向 session/request_permission 请求并阻塞等待审批结果（fail-closed）。"""
        if self.auto_approve:
            self._log(f"auto-approve {request.tool_name}: {request.summary}")
            return DECISION_ALLOW_ONCE

        with self._pending_cond:
            if self._closed or self._eof or cancel_event.is_set():
                return DECISION_DENY
            outgoing_id = self._next_outgoing_id
            self._next_outgoing_id += 1
            self._pending_ids.add(outgoing_id)

        tool_call_id = request.call_id or f"acp-call-{outgoing_id}"
        params: dict[str, Any] = {
            "sessionId": session.session_id,
            "toolCall": {
                "toolCallId": tool_call_id,
                "title": request.summary,
                "kind": map_tool_kind(request.tool_name, request.risk),
                "rawInput": dict(request.args),
            },
            "options": [
                {
                    "optionId": OPTION_ALLOW_ONCE,
                    "name": "允许本次 (Allow once)",
                    "kind": "allow_once",
                },
                {
                    "optionId": OPTION_ALLOW_ALWAYS,
                    "name": "本会话同类自动允许 (Always allow)",
                    "kind": "allow_always",
                },
                {
                    "optionId": OPTION_REJECT_ONCE,
                    "name": "拒绝 (Reject)",
                    "kind": "reject_once",
                },
            ],
        }
        try:
            self._send_json(
                {
                    "jsonrpc": "2.0",
                    "id": outgoing_id,
                    "method": "session/request_permission",
                    "params": params,
                }
            )
        except OSError:
            with self._pending_cond:
                self._pending_ids.discard(outgoing_id)
                self._pending_responses.pop(outgoing_id, None)
            return DECISION_DENY

        deadline = time.monotonic() + self.permission_timeout_seconds
        response: dict[str, Any] | None = None
        with self._pending_cond:
            try:
                while True:
                    if outgoing_id in self._pending_responses:
                        response = self._pending_responses.pop(outgoing_id)
                        break
                    if self._closed or self._eof or cancel_event.is_set():
                        break
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        break
                    # 短片等待 + session/cancel 主动 notify_all，确保毫秒级响应取消与超时。
                    self._pending_cond.wait(timeout=min(remaining, 0.1))
            finally:
                self._pending_ids.discard(outgoing_id)
                self._pending_responses.pop(outgoing_id, None)

        if cancel_event.is_set() or response is None:
            return DECISION_DENY
        if "error" in response and response["error"] is not None:
            return DECISION_DENY

        result = response.get("result")
        if not isinstance(result, dict):
            return DECISION_DENY
        outcome = result.get("outcome")
        if not isinstance(outcome, dict) or outcome.get("outcome") != "selected":
            return DECISION_DENY

        option_id = outcome.get("optionId")
        if option_id == OPTION_ALLOW_ONCE:
            return DECISION_ALLOW_ONCE
        if option_id == OPTION_ALLOW_ALWAYS:
            return DECISION_ALLOW_SESSION
        # 未知 optionId 或 reject_once 均严格 fail-closed 拒绝执行。
        return DECISION_DENY

    def _build_session(
        self,
        cwd: Path,
        session_id: str | None = None,
        mcp_servers_param: Any = None,
        record_to_load: SessionRecord | None = None,
    ) -> AcpSession:
        event_bus = EventBus()
        hook_registry = HookRegistry()
        plugin_manager = PluginManager(event_bus=event_bus, hook_registry=hook_registry)
        if not self.no_default_plugins:
            register_default_plugins(plugin_manager)
        if self.trace_events:
            plugin_manager.register(ConsoleTracerPlugin(stream=self._log_stream))

        load_and_register_shell_hooks(hook_registry, cwd, hooks_path=self.hooks_path)

        mcp_manager = McpManager(workspace_root=cwd)
        try:
            # 1) 连接工作目录 .agent/mcp.json（或 --mcp-config）
            mcp_manager.load_and_connect(plugin_manager, config_path=self.mcp_config_path)
            # 2) 连接客户端通过 session/new 或 session/load 传入的 mcpServers
            extra_configs = parse_acp_mcp_servers(mcp_servers_param)
            connected_names = {cfg.name for cfg in mcp_manager.list_servers()}
            for cfg in extra_configs:
                if cfg.name in connected_names:
                    self._log(f"跳过重复的 MCP 服务器名：{cfg.name}")
                    continue
                mcp_manager.connect_server(cfg, plugin_manager)
                connected_names.add(cfg.name)

            if self._complete_factory is not None:
                complete_fn, client_obj, model_name = self._complete_factory(plugin_manager, cwd)
            else:
                assert self._complete is not None
                complete_fn = self._complete
                client_obj = None
                model_name = self.model or "offline-demo"

            session_store = self._session_store_for(cwd)
            holder: list[AcpSession] = []

            def session_approver(request: ApprovalRequest) -> str:
                if not holder:
                    return DECISION_DENY
                active_session = holder[0]
                return self._request_permission_from_client(
                    active_session,
                    request,
                    active_session.cancel_event,
                )

            agent = Agent(
                self.protocol,
                complete_fn,
                workspace_root=cwd,
                approver=session_approver,
                audit_logger=self.audit_logger,
                model=model_name,
                session_id=session_id,
                session_store=session_store,
                max_context_tokens=self.max_context_tokens,
                plugin_manager=plugin_manager,
            )
            subagent_runner = SubAgentRunner.from_agent(agent, client=client_obj)
            task_scheduler = TaskScheduler(subagent_runner, max_concurrency=self.max_concurrency)
            plugin_manager.register(SubAgentPlugin(task_scheduler))

            if record_to_load is not None:
                agent.load_session_record(record_to_load)

            def on_agent_event(event: AgentEvent) -> None:
                if event.session_id != agent.session_id:
                    return
                if event.event_type == EVENT_TOOL_BEFORE:
                    tool_name = str(event.data.get("tool_name", ""))
                    risk = str(event.data.get("risk", ""))
                    call_id = str(event.data.get("call_id", "") or f"step-{event.step}-{tool_name}")
                    raw_args = event.data.get("args")
                    safe_args = dict(raw_args) if isinstance(raw_args, dict) else {}
                    title = str(event.data.get("title", "") or f"调用工具 {tool_name}")
                    self._send_session_update(
                        agent.session_id,
                        {
                            "sessionUpdate": "tool_call",
                            "toolCallId": call_id,
                            "title": title,
                            "name": tool_name,
                            "kind": map_tool_kind(tool_name, risk),
                            "status": "pending",
                            "rawInput": safe_args,
                        },
                    )
                elif event.event_type == EVENT_TOOL_AFTER:
                    tool_name = str(event.data.get("tool_name", ""))
                    call_id = str(event.data.get("call_id", "") or f"step-{event.step}-{tool_name}")
                    is_error = bool(event.data.get("error", False))
                    preview = str(event.data.get("output_preview", ""))
                    self._send_session_update(
                        agent.session_id,
                        {
                            "sessionUpdate": "tool_call_update",
                            "toolCallId": call_id,
                            "status": "failed" if is_error else "completed",
                            "content": [
                                {
                                    "type": "content",
                                    "content": {"type": "text", "text": preview},
                                }
                            ],
                        },
                    )

            unsubscribe = event_bus.subscribe(on_agent_event)
            initial_title = _extract_first_user_title(agent.history, "")
            session = AcpSession(
                session_id=agent.session_id,
                cwd=cwd,
                agent=agent,
                session_store=session_store,
                mcp_manager=mcp_manager,
                title=initial_title,
                created_at=agent.created_at,
                updated_at=agent.updated_at,
                unsubscribe_events=unsubscribe,
            )
            holder.append(session)
            return session
        except Exception:
            mcp_manager.close_all()
            raise

    def _handle_initialize(self, _params: dict[str, Any]) -> dict[str, Any]:
        return {
            "protocolVersion": ACP_PROTOCOL_VERSION,
            "agentInfo": {
                "name": ACP_AGENT_NAME,
                "title": ACP_AGENT_TITLE,
                "version": ACP_AGENT_VERSION,
            },
            "agentCapabilities": {
                "loadSession": True,
                "promptCapabilities": {
                    "embeddedContext": True,
                    "image": False,
                    "audio": False,
                },
                "sessionCapabilities": {
                    "list": {},
                },
            },
            "authMethods": [],
        }

    def _handle_session_new(self, params: dict[str, Any]) -> dict[str, Any]:
        cwd = self._resolve_cwd(params.get("cwd"))
        try:
            session = self._build_session(cwd=cwd, mcp_servers_param=params.get("mcpServers"))
        except _JsonRpcError:
            raise
        except ValueError as exc:
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, str(exc)) from exc
        except Exception as exc:
            raise _JsonRpcError(JSONRPC_INTERNAL_ERROR, f"创建会话失败：{exc}") from exc

        try:
            session.agent.save_session()
            session.updated_at = session.agent.updated_at
        except Exception as exc:
            session.close()
            raise _JsonRpcError(JSONRPC_INTERNAL_ERROR, f"保存初始会话失败：{exc}") from exc

        with self._sessions_lock:
            self._sessions[session.session_id] = session
        return {"sessionId": session.session_id}

    def _handle_session_list(self, params: dict[str, Any]) -> dict[str, Any]:
        base_cwd = self._resolve_cwd(params.get("cwd"))
        default_store = self._session_store_for(base_cwd)

        entries: dict[str, dict[str, Any]] = {}
        with self._sessions_lock:
            active_snapshot = list(self._sessions.values())

        # 先扫描默认 SessionStore 及活跃会话关联的 SessionStore。
        stores_to_scan: list[tuple[SessionStore, Path]] = [(default_store, base_cwd)]
        seen_dirs: set[Path] = {default_store.session_dir}
        for active in active_snapshot:
            if active.session_store.session_dir not in seen_dirs:
                seen_dirs.add(active.session_store.session_dir)
                stores_to_scan.append((active.session_store, active.cwd))

        for store, store_cwd in stores_to_scan:
            for summary in store.list_sessions():
                title = summary.session_id
                try:
                    loaded = store.load(summary.session_id)
                    title = _extract_first_user_title(loaded.history, summary.session_id)
                except (OSError, ValueError, json.JSONDecodeError):
                    pass
                entries[summary.session_id] = {
                    "sessionId": summary.session_id,
                    "cwd": str(store_cwd),
                    "title": title,
                    "updatedAt": summary.updated_at,
                }

        # 活跃会话的元数据（尤其是准确 cwd、title、最新 updatedAt）覆盖磁盘条目。
        for active in active_snapshot:
            entries[active.session_id] = active.to_summary_dict()

        ordered = sorted(
            entries.values(),
            key=lambda item: (str(item.get("updatedAt", "")), str(item.get("sessionId", ""))),
            reverse=True,
        )
        return {"sessions": ordered}

    def _handle_session_load(self, params: dict[str, Any]) -> dict[str, Any]:
        raw_sid = params.get("sessionId")
        if not isinstance(raw_sid, str) or not raw_sid.strip():
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, "缺少有效的 sessionId")
        try:
            session_id = validate_session_id(raw_sid.strip())
        except ValueError as exc:
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, str(exc)) from exc

        cwd = self._resolve_cwd(params.get("cwd"))
        store = self._session_store_for(cwd)
        try:
            record = store.load(session_id)
        except FileNotFoundError as exc:
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, str(exc)) from exc
        except (OSError, ValueError, json.JSONDecodeError) as exc:
            raise _JsonRpcError(JSONRPC_INTERNAL_ERROR, f"读取会话失败：{exc}") from exc

        try:
            new_session = self._build_session(
                cwd=cwd,
                session_id=session_id,
                mcp_servers_param=params.get("mcpServers"),
                record_to_load=record,
            )
        except _JsonRpcError:
            raise
        except ValueError as exc:
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, str(exc)) from exc
        except Exception as exc:
            raise _JsonRpcError(JSONRPC_INTERNAL_ERROR, f"加载会话失败：{exc}") from exc

        with self._sessions_lock:
            previous = self._sessions.pop(session_id, None)
            self._sessions[session_id] = new_session
        if previous is not None:
            previous.close()

        # 按 ACP 规范，在返回 session/load 结果前把历史对话文本块回放给客户端。
        for update_type, text in extract_replay_chunks(record.history):
            self._send_session_update(
                session_id,
                {
                    "sessionUpdate": update_type,
                    "content": {"type": "text", "text": text},
                },
            )
        return {"sessionId": session_id}

    def _handle_session_cancel(self, params: dict[str, Any]) -> dict[str, Any]:
        raw_sid = params.get("sessionId")
        if not isinstance(raw_sid, str) or not raw_sid.strip():
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, "缺少有效的 sessionId")
        session_id = raw_sid.strip()
        with self._sessions_lock:
            session = self._sessions.get(session_id)
        if session is not None:
            session.cancel()
        # 立即唤醒所有正在等待 session/request_permission 响应的线程。
        with self._pending_cond:
            self._pending_cond.notify_all()
        return {}

    def _handle_session_close(self, params: dict[str, Any]) -> dict[str, Any]:
        raw_sid = params.get("sessionId")
        if not isinstance(raw_sid, str) or not raw_sid.strip():
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, "缺少有效的 sessionId")
        session_id = raw_sid.strip()
        with self._sessions_lock:
            session = self._sessions.pop(session_id, None)
        if session is not None:
            session.cancel()
            with self._pending_cond:
                self._pending_cond.notify_all()
            session.close()
        return {}

    def _dispatch_session_prompt(self, req_id: Any, params: dict[str, Any]) -> None:
        """在独立工作线程执行 session/prompt，避免阻塞主读线程接收权限回包与 cancel 通知。"""
        raw_sid = params.get("sessionId")
        if not isinstance(raw_sid, str) or not raw_sid.strip():
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, "缺少有效的 sessionId")
        session_id = raw_sid.strip()
        with self._sessions_lock:
            session = self._sessions.get(session_id)
        if session is None:
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, f"会话未加载或不存在：{session_id}")

        try:
            prompt_text = extract_prompt_text(params.get("prompt"))
        except ValueError as exc:
            raise _JsonRpcError(JSONRPC_INVALID_PARAMS, str(exc)) from exc

        cancel_event = session.begin_turn()

        def run_turn() -> None:
            emitted_any = [False]

            def on_text(delta: str) -> None:
                if not delta:
                    return
                emitted_any[0] = True
                self._send_session_update(
                    session.session_id,
                    {
                        "sessionUpdate": "agent_message_chunk",
                        "content": {"type": "text", "text": delta},
                    },
                )

            try:
                reply_text = session.agent.send(
                    prompt_text,
                    on_text=on_text,
                    cancel_event=cancel_event,
                )
                if not emitted_any[0] and reply_text:
                    self._send_session_update(
                        session.session_id,
                        {
                            "sessionUpdate": "agent_message_chunk",
                            "content": {"type": "text", "text": reply_text},
                        },
                    )
                session.updated_at = session.agent.updated_at
                if not session.title:
                    session.title = _make_session_title(prompt_text, session.session_id)
                self._send_result(req_id, {"stopReason": STOP_REASON_END_TURN})
            except TurnCancelledError:
                self._send_result(req_id, {"stopReason": STOP_REASON_CANCELLED})
            except MaxStepsError:
                self._send_result(req_id, {"stopReason": STOP_REASON_MAX_TURN_REQUESTS})
            except Exception as exc:  # noqa: BLE001
                self._log(f"session/prompt 执行失败（{session.session_id}）：{exc}")
                self._send_error(req_id, JSONRPC_INTERNAL_ERROR, f"执行 prompt 失败：{exc}")
            finally:
                session.finish_turn()
                with self._sessions_lock:
                    self._worker_threads.discard(threading.current_thread())

        worker = threading.Thread(
            target=run_turn,
            name=f"acp-prompt-{session.session_id}",
            daemon=True,
        )
        session.set_active_thread(worker)
        with self._sessions_lock:
            self._worker_threads.add(worker)
        worker.start()

    def _handle_client_response(self, message: dict[str, Any]) -> None:
        msg_id = message.get("id")
        if not isinstance(msg_id, (int, str)) or isinstance(msg_id, bool):
            return
        with self._pending_cond:
            if msg_id in self._pending_ids:
                self._pending_responses[msg_id] = message
                self._pending_cond.notify_all()

    def _handle_message(self, message: dict[str, Any]) -> None:
        # 1) 没有 method 但包含 id + (result|error) -> 视为 Client 对 Agent 反向请求的响应。
        if "method" not in message and "id" in message and ("result" in message or "error" in message):
            self._handle_client_response(message)
            return

        method = message.get("method")
        has_id = "id" in message and message.get("id") is not None
        req_id = message.get("id")
        if not isinstance(method, str) or not method.strip():
            if has_id:
                self._send_error(req_id, JSONRPC_INVALID_REQUEST, "缺少有效的 method 字段")
            else:
                self._send_error(None, JSONRPC_INVALID_REQUEST, "缺少有效的 method 字段")
            return

        raw_params = message.get("params")
        if raw_params is None:
            params: dict[str, Any] = {}
        elif isinstance(raw_params, dict):
            params = raw_params
        else:
            if has_id:
                self._send_error(req_id, JSONRPC_INVALID_PARAMS, "params 必须是 JSON 对象")
            return

        try:
            if method == "initialize":
                result = self._handle_initialize(params)
                if has_id:
                    self._send_result(req_id, result)
            elif method == "session/new":
                result = self._handle_session_new(params)
                if has_id:
                    self._send_result(req_id, result)
            elif method == "session/list":
                result = self._handle_session_list(params)
                if has_id:
                    self._send_result(req_id, result)
            elif method == "session/load":
                result = self._handle_session_load(params)
                if has_id:
                    self._send_result(req_id, result)
            elif method == "session/prompt":
                if not has_id:
                    raise _JsonRpcError(JSONRPC_INVALID_REQUEST, "session/prompt 必须包含请求 id")
                self._dispatch_session_prompt(req_id, params)
            elif method == "session/cancel":
                result = self._handle_session_cancel(params)
                if has_id:
                    self._send_result(req_id, result)
            elif method == "session/close":
                result = self._handle_session_close(params)
                if has_id:
                    self._send_result(req_id, result)
            else:
                if has_id:
                    self._send_error(req_id, JSONRPC_METHOD_NOT_FOUND, f"不支持的方法：{method}")
        except _JsonRpcError as exc:
            if has_id:
                self._send_error(req_id, exc.code, exc.message)
        except Exception as exc:  # noqa: BLE001
            self._log(f"处理方法 {method} 异常：{exc}")
            if has_id:
                self._send_error(req_id, JSONRPC_INTERNAL_ERROR, str(exc))

    def serve_forever(self) -> None:
        """持续读取 input_stream 中的换行分隔 JSON-RPC 2.0 帧直到 EOF，并在退出时清理全部会话。"""
        try:
            for raw_line in self._input:
                line = raw_line.strip()
                if not line:
                    continue
                try:
                    parsed = json.loads(line)
                except json.JSONDecodeError as exc:
                    self._send_error(None, JSONRPC_PARSE_ERROR, f"JSON 解析失败：{exc}")
                    continue
                if not isinstance(parsed, dict):
                    self._send_error(None, JSONRPC_INVALID_REQUEST, "JSON-RPC 消息顶层必须是对象")
                    continue
                self._handle_message(parsed)
        finally:
            self.close()

    def close(self) -> None:
        """幂等关闭服务器：通知等待线程、取消并清理全部活跃会话与 MCP 子进程。"""
        with self._pending_cond:
            self._eof = True
            self._closed = True
            self._pending_cond.notify_all()

        with self._sessions_lock:
            sessions = list(self._sessions.values())
            self._sessions.clear()
            workers = list(self._worker_threads)

        for session in sessions:
            session.cancel()
        with self._pending_cond:
            self._pending_cond.notify_all()
        for worker in workers:
            if worker is not threading.current_thread() and worker.is_alive():
                worker.join(timeout=2.0)
        for session in sessions:
            session.close(join_timeout=1.0)

    def __repr__(self) -> str:
        with self._sessions_lock:
            active_count = len(self._sessions)
        return (
            f"AcpServer(protocol={self.protocol!r}, default_workspace={str(self.default_workspace)!r}, "
            f"auto_approve={self.auto_approve}, active_sessions={active_count})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, AcpServer):
            return NotImplemented
        return (
            self.protocol == other.protocol
            and self.default_workspace == other.default_workspace
            and self.model == other.model
            and self.session_dir == other.session_dir
            and self.auto_approve == other.auto_approve
        )
