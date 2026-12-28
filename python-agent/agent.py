"""一次 send 是一轮用户对话；支持工具审批、审计日志、会话持久化、上下文压缩、事件总线、插件与 Hook 管道。"""

from collections.abc import Callable
import copy
import json
from pathlib import Path
import threading
import time
from typing import Any

from events import (
    EVENT_COMPACTION,
    EVENT_LLM_REQUEST,
    EVENT_LLM_RESPONSE,
    EVENT_TOOL_AFTER,
    EVENT_TOOL_BEFORE,
    EVENT_TURN_END,
    EVENT_TURN_START,
    EventBus,
)
from hooks import HookRegistry, ToolAfterContext, ToolHookContext
from plugins import PluginManager
from session import (
    CompactionResult,
    ContextStats,
    DEFAULT_COMPACT_TRIGGER_RATIO,
    DEFAULT_KEEP_RECENT_TURNS,
    DEFAULT_MAX_CONTEXT_TOKENS,
    SESSION_SCHEMA_VERSION,
    SessionRecord,
    SessionStore,
    compact_history,
    estimate_tokens,
    generate_session_id,
    group_history_turns,
    utc_now_iso,
    validate_session_id,
)
from tools import (
    ApprovalRequest,
    DECISION_ALLOW_ONCE,
    DECISION_ALLOW_SESSION,
    DECISION_DENY,
    RISK_READ_ONLY,
    build_approval_request,
    resolve_workspace_root,
)

MAX_STEPS = 12
MAX_TOOL_PREVIEW_CHARS = 2000
SYSTEM = (
    "你是运行在受控工作目录内的编程助手。"
    "可用工具包括：runtime_version、list_files、read_file、write_file、edit_file、shell。"
    "查询本机或工作目录信息时必须调用对应工具，不要猜测；"
    "查询运行时版本请调用 runtime_version，按工具返回的完整版本回答。"
    "如果用户拒绝了某次工具调用，请尊重用户决定，说明情况或给出替代方案，不要反复强行重试。"
)


class TurnCancelledError(Exception):
    """当前对话轮次被外部取消（例如 ACP session/cancel），类似 Java 的 CancellationException。"""


class MaxStepsError(RuntimeError):
    """单轮对话达到最大模型推理步数上限（RuntimeError 子类，保持与旧版测试完全兼容）。"""


def _check_cancelled(cancel_event: threading.Event | None) -> None:
    if cancel_event is not None and cancel_event.is_set():
        raise TurnCancelledError("当前轮次已被取消")


def _preview_tool_output(text: str, limit: int = MAX_TOOL_PREVIEW_CHARS) -> str:
    if len(text) <= limit:
        return text
    return text[: max(0, limit - 3)] + "..."


class Usage:
    """单次模型调用的 Token 用量，显式写出 __init__ 方便对照 Java POJO。"""

    def __init__(
        self,
        input_tokens: int = 0,
        output_tokens: int = 0,
        total_tokens: int | None = None,
    ) -> None:
        self.input_tokens = input_tokens
        self.output_tokens = output_tokens
        self.total_tokens = (input_tokens + output_tokens) if total_tokens is None else total_tokens

    def __repr__(self) -> str:
        return (
            f"Usage(input_tokens={self.input_tokens}, "
            f"output_tokens={self.output_tokens}, total_tokens={self.total_tokens})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, Usage):
            return NotImplemented
        return (
            self.input_tokens == other.input_tokens
            and self.output_tokens == other.output_tokens
            and self.total_tokens == other.total_tokens
        )


class SessionUsage:
    """整个会话累计的模型请求次数、Token 用量与总耗时（毫秒），线程安全支持并发 SubAgent 汇总。"""

    def __init__(
        self,
        requests: int = 0,
        input_tokens: int = 0,
        output_tokens: int = 0,
        total_tokens: int = 0,
        total_latency_ms: int = 0,
    ) -> None:
        self._lock = threading.Lock()
        self.requests = requests
        self.input_tokens = input_tokens
        self.output_tokens = output_tokens
        self.total_tokens = total_tokens
        self.total_latency_ms = total_latency_ms

    def record(self, usage: Usage, duration_ms: int) -> None:
        with self._lock:
            self.requests += 1
            self.input_tokens += usage.input_tokens
            self.output_tokens += usage.output_tokens
            self.total_tokens += usage.total_tokens
            self.total_latency_ms += duration_ms

    def merge(self, other: "SessionUsage") -> None:
        """线程安全地将子代理（SubAgent）的累计用量并入父会话。"""
        snapshot = other.to_dict()
        with self._lock:
            self.requests += snapshot["requests"]
            self.input_tokens += snapshot["input_tokens"]
            self.output_tokens += snapshot["output_tokens"]
            self.total_tokens += snapshot["total_tokens"]
            self.total_latency_ms += snapshot["total_latency_ms"]

    def reset(self) -> None:
        with self._lock:
            self.requests = 0
            self.input_tokens = 0
            self.output_tokens = 0
            self.total_tokens = 0
            self.total_latency_ms = 0

    def format_summary(self) -> str:
        snapshot = self.to_dict()
        return (
            f"请求 {snapshot['requests']} 次 | "
            f"输入 {snapshot['input_tokens']} tokens | "
            f"输出 {snapshot['output_tokens']} tokens | "
            f"合计 {snapshot['total_tokens']} tokens | "
            f"总耗时 {snapshot['total_latency_ms']} ms"
        )

    def to_dict(self) -> dict[str, int]:
        with self._lock:
            return {
                "requests": self.requests,
                "input_tokens": self.input_tokens,
                "output_tokens": self.output_tokens,
                "total_tokens": self.total_tokens,
                "total_latency_ms": self.total_latency_ms,
            }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "SessionUsage":
        return cls(
            requests=int(data.get("requests", 0)),
            input_tokens=int(data.get("input_tokens", 0)),
            output_tokens=int(data.get("output_tokens", 0)),
            total_tokens=int(data.get("total_tokens", 0)),
            total_latency_ms=int(data.get("total_latency_ms", 0)),
        )

    def __repr__(self) -> str:
        snapshot = self.to_dict()
        return (
            f"SessionUsage(requests={snapshot['requests']}, input_tokens={snapshot['input_tokens']}, "
            f"output_tokens={snapshot['output_tokens']}, total_tokens={snapshot['total_tokens']}, "
            f"total_latency_ms={snapshot['total_latency_ms']})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, SessionUsage):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class AuditEvent:
    """单次工具调用的结构化审计记录（执行与拒绝都会记录）。"""

    def __init__(
        self,
        timestamp: str,
        tool_name: str,
        risk: str,
        decision: str,
        duration_ms: int,
        error: bool,
        summary: str,
    ) -> None:
        self.timestamp = timestamp
        self.tool_name = tool_name
        self.risk = risk
        self.decision = decision
        self.duration_ms = duration_ms
        self.error = error
        self.summary = summary

    def to_dict(self) -> dict[str, Any]:
        return {
            "timestamp": self.timestamp,
            "tool_name": self.tool_name,
            "risk": self.risk,
            "decision": self.decision,
            "duration_ms": self.duration_ms,
            "error": self.error,
            "summary": self.summary,
        }

    def __repr__(self) -> str:
        return (
            f"AuditEvent(timestamp={self.timestamp!r}, tool_name={self.tool_name!r}, "
            f"risk={self.risk!r}, decision={self.decision!r}, "
            f"duration_ms={self.duration_ms}, error={self.error}, summary={self.summary!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, AuditEvent):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class JsonlAuditLogger:
    """将每条 AuditEvent 以 JSONL（每行一条 JSON）追加写入文件（线程安全）。"""

    def __init__(self, file_path: str | Path) -> None:
        self.path = Path(file_path)
        self._lock = threading.Lock()

    def __call__(self, event: AuditEvent) -> None:
        line = json.dumps(event.to_dict(), ensure_ascii=False)
        with self._lock:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            with self.path.open("a", encoding="utf-8") as handle:
                handle.write(line + "\n")


class Call:
    """模型发起的一次工具调用请求，显式写出 __init__ 方便对照 Java 构造方法。"""

    def __init__(self, call_id: str, name: str, args: dict[str, Any]) -> None:
        # 形参用 call_id 避免遮蔽 Python 内置函数 id()，字段名仍保持 self.id。
        self.id = call_id
        self.name = name
        self.args = args

    def __repr__(self) -> str:
        return f"Call(id={self.id!r}, name={self.name!r}, args={self.args!r})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, Call):
            return NotImplemented
        return self.id == other.id and self.name == other.name and self.args == other.args


class Reply:
    """单次模型调用的结构化结果，附带 Token 用量与延迟。"""

    def __init__(
        self,
        text: str,
        calls: list[Call],
        items: list[dict[str, Any]],
        usage: Usage | None = None,
        duration_ms: int = 0,
    ) -> None:
        self.text = text
        self.calls = calls
        # 保留每种协议原生的助手消息，尤其是工具 ID 和推理签名。
        self.items = items
        self.usage = usage if usage is not None else Usage()
        self.duration_ms = duration_ms

    def __repr__(self) -> str:
        return (
            f"Reply(text={self.text!r}, calls={self.calls!r}, items={self.items!r}, "
            f"usage={self.usage!r}, duration_ms={self.duration_ms})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, Reply):
            return NotImplemented
        return (
            self.text == other.text
            and self.calls == other.calls
            and self.items == other.items
            and self.usage == other.usage
            and self.duration_ms == other.duration_ms
        )


# 类似 Java 的 Consumer<String>，流式输出时每收到一段文本就回调一次。
TextCallback = Callable[[str], None]
# 类似 Java 的函数式接口 LlmClient.chat(history, onText) -> Reply。
CompleteFn = Callable[[list[dict[str, Any]], TextCallback | None], Reply]
# 类似 Java 的 Function<ApprovalRequest, ApprovalDecision>，返回 allow_once / allow_session / deny。
Approver = Callable[[ApprovalRequest], str]
# 类似 Java 的 Consumer<AuditEvent>，每次工具调用（含拒绝）都会回调。
AuditLogger = Callable[[AuditEvent], None]


class Agent:
    def __init__(
        self,
        protocol: str,
        complete: CompleteFn,
        workspace_root: str | Path = ".",
        approver: Approver | None = None,
        audit_logger: AuditLogger | None = None,
        model: str = "",
        session_id: str | None = None,
        session_store: SessionStore | None = None,
        max_context_tokens: int = DEFAULT_MAX_CONTEXT_TOKENS,
        compact_trigger_ratio: float = DEFAULT_COMPACT_TRIGGER_RATIO,
        keep_recent_turns: int = DEFAULT_KEEP_RECENT_TURNS,
        event_bus: EventBus | None = None,
        hook_registry: HookRegistry | None = None,
        plugin_manager: PluginManager | None = None,
        max_steps: int = MAX_STEPS,
        system_prompt: str = SYSTEM,
    ) -> None:
        if max_context_tokens <= 0:
            raise ValueError("max_context_tokens 必须大于 0")
        if not (0 < compact_trigger_ratio <= 1.0):
            raise ValueError("compact_trigger_ratio 必须在 (0, 1] 范围内")
        if keep_recent_turns < 1:
            raise ValueError("keep_recent_turns 必须大于等于 1")
        if max_steps < 1:
            raise ValueError("max_steps 必须大于等于 1")
        self.protocol = protocol
        self.complete = complete
        self.workspace_root = resolve_workspace_root(workspace_root)
        # fail-closed：未提供 approver 时，所有非 read_only 工具都会被自动拒绝。
        self.approver = approver
        self.audit_logger = audit_logger
        self.model = model
        self.session_store = session_store
        self.session_id = validate_session_id(session_id) if session_id else generate_session_id()
        self.created_at = utc_now_iso()
        self.updated_at = self.created_at
        self.max_context_tokens = max_context_tokens
        self.compact_trigger_ratio = compact_trigger_ratio
        self.keep_recent_turns = keep_recent_turns
        self.max_steps = max_steps
        self.system_prompt = system_prompt
        self.compactions = 0
        self.history: list[dict[str, Any]] = []
        # 记录本会话用户选择“本会话自动允许”的工具名，reset() / load_session() 时清空。
        self.session_approved_tools: set[str] = set()
        # 统计本会话的模型请求次数、Token 用量与累计耗时，reset() 时清零。
        self.usage = SessionUsage()
        # Stage 5：统一接线事件总线、Hook 管道与插件管理器（默认提供空实例，保持旧调用零侵入）。
        if plugin_manager is not None:
            self.plugin_manager = plugin_manager
            self.event_bus = event_bus if event_bus is not None else plugin_manager.event_bus
            self.hook_registry = hook_registry if hook_registry is not None else plugin_manager.hook_registry
        else:
            self.event_bus = event_bus if event_bus is not None else EventBus()
            self.hook_registry = hook_registry if hook_registry is not None else HookRegistry()
            self.plugin_manager = PluginManager(event_bus=self.event_bus, hook_registry=self.hook_registry)

    def reset(self) -> None:
        self.history.clear()
        self.session_approved_tools.clear()
        self.usage.reset()
        self.compactions = 0
        self.updated_at = utc_now_iso()

    def context_stats(self) -> ContextStats:
        tokens = estimate_tokens(self.history)
        turns = len(group_history_turns(self.history))
        ratio = tokens / self.max_context_tokens if self.max_context_tokens > 0 else 0.0
        return ContextStats(
            messages=len(self.history),
            turns=turns,
            estimated_tokens=tokens,
            max_context_tokens=self.max_context_tokens,
            usage_ratio=ratio,
            compactions=self.compactions,
        )

    def to_session_record(self) -> SessionRecord:
        return SessionRecord(
            version=SESSION_SCHEMA_VERSION,
            session_id=self.session_id,
            protocol=self.protocol,
            model=self.model,
            created_at=self.created_at,
            updated_at=self.updated_at,
            history=self.history,
            usage=self.usage.to_dict(),
            compactions=self.compactions,
        )

    def save_session(self) -> Path:
        if self.session_store is None:
            raise RuntimeError("当前未配置 SessionStore，无法保存会话")
        self.updated_at = utc_now_iso()
        return self.session_store.save(self.to_session_record())

    def load_session_record(self, record: SessionRecord) -> None:
        if record.protocol and record.protocol != self.protocol:
            raise ValueError(
                f"会话协议不匹配：当前协议为 {self.protocol}，但会话 {record.session_id} 为 {record.protocol}"
            )
        self.session_id = record.session_id
        self.created_at = record.created_at or utc_now_iso()
        self.updated_at = record.updated_at or self.created_at
        if record.model and not self.model:
            self.model = record.model
        self.history = copy.deepcopy(record.history)
        self.usage = SessionUsage.from_dict(record.usage)
        self.compactions = record.compactions
        # 安全要求：切换或恢复会话时清空本会话自动允许的工具授权，防止权限跨会话泄漏。
        self.session_approved_tools.clear()

    def load_session(self, session_id: str) -> SessionRecord:
        if self.session_store is None:
            raise RuntimeError("当前未配置 SessionStore，无法加载会话")
        record = self.session_store.load(session_id)
        self.load_session_record(record)
        return record

    def resume_latest(self) -> SessionRecord | None:
        if self.session_store is None:
            raise RuntimeError("当前未配置 SessionStore，无法恢复会话")
        record = self.session_store.find_latest()
        if record is None:
            return None
        self.load_session_record(record)
        return record

    def _run_compaction(
        self,
        target_history: list[dict[str, Any]],
        keep_recent_turns: int,
    ) -> tuple[list[dict[str, Any]], CompactionResult, list[tuple[Usage, int]]]:
        summary_usage: list[tuple[Usage, int]] = []

        def tracked_complete(summary_hist: list[dict[str, Any]], on_text: TextCallback | None) -> Reply:
            reply = self.complete(summary_hist, on_text)
            summary_usage.append((reply.usage, reply.duration_ms))
            return reply

        new_history, result = compact_history(
            target_history,
            tracked_complete,
            keep_recent_turns=keep_recent_turns,
        )
        return new_history, result, summary_usage

    def _emit_compaction_event(self, trigger: str, result: CompactionResult) -> None:
        self.event_bus.emit(
            EVENT_COMPACTION,
            session_id=self.session_id,
            step=0,
            data={
                "trigger": trigger,
                "before_messages": result.before_messages,
                "after_messages": result.after_messages,
                "before_tokens": result.before_tokens,
                "after_tokens": result.after_tokens,
                "summarized_turns": result.summarized_turns,
                "kept_turns": result.kept_turns,
                "used_fallback": result.used_fallback,
            },
        )

    def compact(self, keep_recent_turns: int | None = None) -> CompactionResult:
        keep = self.keep_recent_turns if keep_recent_turns is None else keep_recent_turns
        new_history, result, summary_usage = self._run_compaction(self.history, keep)
        if result.compacted:
            self.history = new_history
            self.compactions += 1
            for usage_item, duration_ms in summary_usage:
                self.usage.record(usage_item, duration_ms)
            self.updated_at = utc_now_iso()
            if self.session_store is not None:
                self.session_store.save(self.to_session_record())
            self._emit_compaction_event("manual", result)
        return result

    def _emit_audit(
        self,
        tool_name: str,
        risk: str,
        decision: str,
        started_at: float,
        error: bool,
        summary: str,
    ) -> None:
        if self.audit_logger is None:
            return
        duration_ms = int((time.monotonic() - started_at) * 1000)
        event = AuditEvent(
            timestamp=utc_now_iso(),
            tool_name=tool_name,
            risk=risk,
            decision=decision,
            duration_ms=duration_ms,
            error=error,
            summary=summary,
        )
        self.audit_logger(event)

    def _run_call(
        self,
        call: Call,
        step: int = 0,
        cancel_event: threading.Event | None = None,
    ) -> tuple[str, bool]:
        _check_cancelled(cancel_event)
        started_at = time.monotonic()
        spec = self.plugin_manager.get_tool_spec(call.name)
        if spec is None:
            if not self.plugin_manager.is_tool_allowed(call.name):
                message = f"当前环境禁止调用工具：{call.name}"
            else:
                message = f"未知工具：{call.name}"
            safe_args = call.args if isinstance(call.args, dict) else {}
            self.event_bus.emit(
                EVENT_TOOL_BEFORE,
                session_id=self.session_id,
                step=step,
                data={
                    "call_id": call.id,
                    "tool_name": call.name,
                    "risk": "unknown",
                    "args": safe_args,
                    "title": f"调用工具 {call.name}",
                },
            )
            self._emit_audit(call.name, "unknown", "rejected", started_at, True, message)
            duration_ms = int((time.monotonic() - started_at) * 1000)
            self.event_bus.emit(
                EVENT_TOOL_AFTER,
                session_id=self.session_id,
                step=step,
                data={
                    "call_id": call.id,
                    "tool_name": call.name,
                    "risk": "unknown",
                    "decision": "rejected",
                    "error": True,
                    "duration_ms": duration_ms,
                    "output_length": len(message),
                    "output_preview": _preview_tool_output(message),
                },
            )
            return message, True
        if not isinstance(call.args, dict):
            message = "工具参数必须是 JSON 对象"
            self.event_bus.emit(
                EVENT_TOOL_BEFORE,
                session_id=self.session_id,
                step=step,
                data={
                    "call_id": call.id,
                    "tool_name": call.name,
                    "risk": spec.risk,
                    "args": {},
                    "title": f"调用工具 {call.name}",
                },
            )
            self._emit_audit(call.name, spec.risk, "rejected", started_at, True, message)
            duration_ms = int((time.monotonic() - started_at) * 1000)
            self.event_bus.emit(
                EVENT_TOOL_AFTER,
                session_id=self.session_id,
                step=step,
                data={
                    "call_id": call.id,
                    "tool_name": call.name,
                    "risk": spec.risk,
                    "decision": "rejected",
                    "error": True,
                    "duration_ms": duration_ms,
                    "output_length": len(message),
                    "output_preview": _preview_tool_output(message),
                },
            )
            return message, True

        initial_request = build_approval_request(spec, call.args, call_id=call.id)

        # 1. 发布 tool_before 事件
        self.event_bus.emit(
            EVENT_TOOL_BEFORE,
            session_id=self.session_id,
            step=step,
            data={
                "call_id": call.id,
                "tool_name": call.name,
                "risk": spec.risk,
                "args": dict(call.args),
                "title": initial_request.summary,
            },
        )

        # 2. 依次运行 before_tool Hook（若任一拦截，直接短路，绝不触发审批与执行）
        before_ctx = ToolHookContext(
            session_id=self.session_id,
            step=step,
            tool_name=call.name,
            risk=spec.risk,
            args=dict(call.args),
        )
        hook_decision = self.hook_registry.run_before_tool(before_ctx)
        if hook_decision.blocked:
            reason = hook_decision.reason or "安全策略拒绝"
            message = f"Hook 拦截了本次工具调用（{call.name}）：{reason}"
            self._emit_audit(call.name, spec.risk, "blocked_by_hook", started_at, True, reason)
            duration_ms = int((time.monotonic() - started_at) * 1000)
            self.event_bus.emit(
                EVENT_TOOL_AFTER,
                session_id=self.session_id,
                step=step,
                data={
                    "call_id": call.id,
                    "tool_name": call.name,
                    "risk": spec.risk,
                    "decision": "blocked_by_hook",
                    "error": True,
                    "duration_ms": duration_ms,
                    "blocked_by_hook": True,
                    "reason": reason,
                    "output_length": len(message),
                    "output_preview": _preview_tool_output(message),
                },
            )
            return message, True

        effective_args = dict(hook_decision.args) if hook_decision.args is not None else dict(call.args)

        # 3. 权限审批与工具执行（同时支持内置工具和插件注册的自定义工具）
        request = build_approval_request(spec, effective_args, call_id=call.id)
        if spec.risk == RISK_READ_ONLY:
            decision = "auto_read_only"
        elif call.name in self.session_approved_tools:
            decision = DECISION_ALLOW_SESSION
        elif self.approver is None:
            message = f"用户拒绝了本次工具调用（{call.name}）"
            self._emit_audit(call.name, spec.risk, DECISION_DENY, started_at, True, request.summary)
            duration_ms = int((time.monotonic() - started_at) * 1000)
            self.event_bus.emit(
                EVENT_TOOL_AFTER,
                session_id=self.session_id,
                step=step,
                data={
                    "call_id": call.id,
                    "tool_name": call.name,
                    "risk": spec.risk,
                    "decision": DECISION_DENY,
                    "error": True,
                    "duration_ms": duration_ms,
                    "output_length": len(message),
                    "output_preview": _preview_tool_output(message),
                },
            )
            return message, True
        else:
            decision = self.approver(request)
            if cancel_event is not None and cancel_event.is_set():
                cancel_msg = f"工具调用已取消（{call.name}）"
                self._emit_audit(call.name, spec.risk, "cancelled", started_at, True, request.summary)
                duration_ms = int((time.monotonic() - started_at) * 1000)
                self.event_bus.emit(
                    EVENT_TOOL_AFTER,
                    session_id=self.session_id,
                    step=step,
                    data={
                        "call_id": call.id,
                        "tool_name": call.name,
                        "risk": spec.risk,
                        "decision": "cancelled",
                        "error": True,
                        "duration_ms": duration_ms,
                        "output_length": len(cancel_msg),
                        "output_preview": _preview_tool_output(cancel_msg),
                    },
                )
                raise TurnCancelledError("当前轮次已被取消")
            if decision == DECISION_ALLOW_SESSION:
                self.session_approved_tools.add(call.name)
            elif decision != DECISION_ALLOW_ONCE:
                message = f"用户拒绝了本次工具调用（{call.name}）"
                self._emit_audit(call.name, spec.risk, DECISION_DENY, started_at, True, request.summary)
                duration_ms = int((time.monotonic() - started_at) * 1000)
                self.event_bus.emit(
                    EVENT_TOOL_AFTER,
                    session_id=self.session_id,
                    step=step,
                    data={
                        "call_id": call.id,
                        "tool_name": call.name,
                        "risk": spec.risk,
                        "decision": DECISION_DENY,
                        "error": True,
                        "duration_ms": duration_ms,
                        "output_length": len(message),
                        "output_preview": _preview_tool_output(message),
                    },
                )
                return message, True

        _check_cancelled(cancel_event)
        text, error = self.plugin_manager.execute_tool(call.name, effective_args, self.workspace_root)

        # 4. 依次运行 after_tool Hook，在返回模型前完成脱敏、改写或后置检查
        exec_duration_ms = int((time.monotonic() - started_at) * 1000)
        after_ctx = ToolAfterContext(
            session_id=self.session_id,
            step=step,
            tool_name=call.name,
            risk=spec.risk,
            args=effective_args,
            output=text,
            error=error,
            duration_ms=exec_duration_ms,
        )
        text = self.hook_registry.run_after_tool(after_ctx)

        # 5. 记录审计并发布 tool_after 事件
        self._emit_audit(call.name, spec.risk, decision, started_at, error, request.summary)
        final_duration_ms = int((time.monotonic() - started_at) * 1000)
        self.event_bus.emit(
            EVENT_TOOL_AFTER,
            session_id=self.session_id,
            step=step,
            data={
                "call_id": call.id,
                "tool_name": call.name,
                "risk": spec.risk,
                "decision": decision,
                "error": error,
                "duration_ms": final_duration_ms,
                "output_length": len(text),
                "output_preview": _preview_tool_output(text),
            },
        )
        _check_cancelled(cancel_event)
        return text, error

    def _tool_results(
        self,
        calls: list[Call],
        step: int = 0,
        cancel_event: threading.Event | None = None,
    ) -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        for call in calls:
            _check_cancelled(cancel_event)
            text, error = self._run_call(call, step=step, cancel_event=cancel_event)
            if self.protocol == "chat":
                items.append({"role": "tool", "tool_call_id": call.id, "content": text})
            elif self.protocol == "responses":
                items.append({"type": "function_call_output", "call_id": call.id, "output": text})
            else:
                items.append({"type": "tool_result", "tool_use_id": call.id, "content": text, "is_error": error})
            _check_cancelled(cancel_event)
        if self.protocol == "anthropic":
            return [{"role": "user", "content": items}]
        return items

    def send(
        self,
        question: str,
        on_text: TextCallback | None = None,
        cancel_event: threading.Event | None = None,
    ) -> str:
        if not question.strip():
            raise ValueError("问题不能为空")
        pending = copy.deepcopy(self.history)
        pending.append({"role": "user", "content": question})

        self.event_bus.emit(
            EVENT_TURN_START,
            session_id=self.session_id,
            step=0,
            data={"question_length": len(question), "history_messages": len(self.history)},
        )

        auto_compacted = False
        pending_usage: list[tuple[Usage, int]] = []
        steps_executed = 0
        try:
            _check_cancelled(cancel_event)
            threshold = int(self.max_context_tokens * self.compact_trigger_ratio)
            if estimate_tokens(pending) >= threshold and len(group_history_turns(pending)) > self.keep_recent_turns:
                compacted_history, comp_result, comp_usage = self._run_compaction(pending, self.keep_recent_turns)
                if comp_result.compacted:
                    pending = compacted_history
                    auto_compacted = True
                    pending_usage.extend(comp_usage)
                    self._emit_compaction_event("auto", comp_result)

            for step in range(self.max_steps):
                _check_cancelled(cancel_event)
                step_no = step + 1
                steps_executed = step_no
                self.event_bus.emit(
                    EVENT_LLM_REQUEST,
                    session_id=self.session_id,
                    step=step_no,
                    data={
                        "protocol": self.protocol,
                        "model": self.model,
                        "message_count": len(pending),
                        "streaming": on_text is not None,
                    },
                )
                # complete 对应 Java 的 LlmClient.chat，on_text 对应 Consumer<String>。
                reply = self.complete(pending, on_text)
                self.event_bus.emit(
                    EVENT_LLM_RESPONSE,
                    session_id=self.session_id,
                    step=step_no,
                    data={
                        "tool_calls": len(reply.calls),
                        "text_length": len(reply.text),
                        "input_tokens": reply.usage.input_tokens,
                        "output_tokens": reply.usage.output_tokens,
                        "total_tokens": reply.usage.total_tokens,
                        "duration_ms": reply.duration_ms,
                    },
                )
                _check_cancelled(cancel_event)
                pending_usage.append((reply.usage, reply.duration_ms))
                pending.extend(reply.items)
                if not reply.calls:
                    if not reply.text.strip():
                        raise ValueError("模型回复为空")
                    # 事务式提交：只有整轮成功后才提交历史、用量、压缩计数并落盘，失败或取消时全部回滚。
                    self.history = pending
                    for usage_item, duration_ms in pending_usage:
                        self.usage.record(usage_item, duration_ms)
                    if auto_compacted:
                        self.compactions += 1
                    self.updated_at = utc_now_iso()
                    if self.session_store is not None:
                        self.session_store.save(self.to_session_record())
                    self.event_bus.emit(
                        EVENT_TURN_END,
                        session_id=self.session_id,
                        step=step_no,
                        data={"success": True, "reply_length": len(reply.text)},
                    )
                    return reply.text
                if step == self.max_steps - 1:
                    break
                # extend 相当于 Java 的 addAll，下一次推理会看到这些工具结果。
                pending.extend(self._tool_results(reply.calls, step=step_no, cancel_event=cancel_event))
            raise MaxStepsError(f"已达到 {self.max_steps} 次模型调用上限")
        except Exception as exc:
            self.event_bus.emit(
                EVENT_TURN_END,
                session_id=self.session_id,
                step=steps_executed,
                data={
                    "success": False,
                    "cancelled": isinstance(exc, TurnCancelledError),
                    "error": str(exc),
                },
            )
            raise
