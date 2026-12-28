"""Stage 6 SubAgent 委派与有界并发任务调度器（隔离上下文、角色提示词、防递归与 Token 汇总）。"""

from collections import deque
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
import copy
import json
from pathlib import Path
import secrets
import threading
import time
from typing import Any

from agent import Agent, Approver, AuditLogger, CompleteFn, SessionUsage
from client import Client
from events import EVENT_SUBAGENT_END, EVENT_SUBAGENT_START, EventBus
from hooks import HookRegistry
from plugins import AgentPlugin, PluginContext, PluginManager
from session import utc_now_iso
from tools import RISK_READ_ONLY, ToolSpec, resolve_workspace_root

DEFAULT_SUBAGENT_MAX_STEPS = 6
MAX_SUBAGENT_MAX_STEPS = 8
DEFAULT_MAX_CONCURRENCY = 3
MAX_ALLOWED_CONCURRENCY = 5
DEFAULT_TASK_HISTORY_LIMIT = 100

ROLE_RESEARCH = "research"
ROLE_REVIEWER = "reviewer"
ROLE_IMPLEMENTER = "implementer"
VALID_SUBAGENT_ROLES = (ROLE_RESEARCH, ROLE_REVIEWER, ROLE_IMPLEMENTER)

# SubAgent 工具白名单：默认只读；即使 allow_write=True 也绝不暴露 delegate_task / run_parallel_tasks（防递归）。
READ_ONLY_TOOL_NAMES: frozenset[str] = frozenset({"runtime_version", "list_files", "read_file"})
WORKSPACE_TOOL_NAMES: frozenset[str] = frozenset(
    {"runtime_version", "list_files", "read_file", "write_file", "edit_file", "shell"}
)
SUBAGENT_TOOL_NAMES: frozenset[str] = frozenset({"delegate_task", "run_parallel_tasks"})

# 类似 Java 的 BiFunction<String, List<ToolSpec>, CompleteFn>，便于测试或自定义子代理模型调用器。
ChildCompleteFactory = Callable[[str, list[ToolSpec]], CompleteFn]

ROLE_SYSTEM_PROMPTS: dict[str, str] = {
    ROLE_RESEARCH: (
        "你是一个只读调研型 SubAgent（role=research）。"
        "请只使用提供的工具收集事实、核对文件内容与运行时信息，不要臆测；"
        "完成后返回简洁、结构化且带证据的中文结论。"
    ),
    ROLE_REVIEWER: (
        "你是一个代码与配置审查型 SubAgent（role=reviewer）。"
        "请仔细阅读目标文件，关注缺陷、安全风险、边界条件与代码规范，"
        "完成后给出清晰、可执行的中文审查意见。"
    ),
    ROLE_IMPLEMENTER: (
        "你是一个专注实现型 SubAgent（role=implementer）。"
        "先阅读相关上下文再做最小化、精确的改动（仅在具备写入权限时修改文件），"
        "完成后汇报改动摘要与验证结果。"
    ),
}


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _preview_text(text: str, limit: int = 80) -> str:
    cleaned = " ".join(text.strip().split())
    if len(cleaned) <= limit:
        return cleaned
    return cleaned[: limit - 3] + "..."


def build_subagent_system_prompt(role: str, allow_write: bool) -> str:
    """根据子代理角色与读写权限生成受限系统提示词。"""
    base = ROLE_SYSTEM_PROMPTS[role]
    if allow_write:
        perm = "当前允许使用工作目录读写与命令工具（受审批与安全 Hook 约束），禁止再次委派子代理。"
    else:
        perm = "当前处于严格只读模式（仅可使用 runtime_version、list_files、read_file），禁止写入、执行命令或再委派子代理。"
    return f"{base}\n{perm}"


class SubAgentTask:
    """描述一次 SubAgent 委派任务（显式 __init__/__repr__/__eq__ 便于对照 Java POJO）。"""

    def __init__(
        self,
        prompt: str,
        role: str = ROLE_RESEARCH,
        allow_write: bool = False,
        max_steps: int = DEFAULT_SUBAGENT_MAX_STEPS,
        task_id: str = "",
    ) -> None:
        if not isinstance(prompt, str) or not prompt.strip():
            raise ValueError("SubAgent 任务 prompt 不能为空")
        if not isinstance(role, str):
            raise ValueError("SubAgent role 必须是字符串")
        normalized_role = role.strip().lower()
        if normalized_role not in VALID_SUBAGENT_ROLES:
            raise ValueError(f"不支持的 SubAgent role：{role!r}（可选：{', '.join(VALID_SUBAGENT_ROLES)}）")
        if not isinstance(allow_write, bool):
            raise ValueError("SubAgent allow_write 必须是布尔值")
        if not _is_strict_int(max_steps) or max_steps < 1:
            raise ValueError("SubAgent max_steps 必须是大于等于 1 的整数")
        self.prompt = prompt.strip()
        self.role = normalized_role
        self.allow_write = allow_write
        # 硬性上限保护：防止子代理无限循环消耗预算。
        self.max_steps = min(max_steps, MAX_SUBAGENT_MAX_STEPS)
        self.task_id = task_id.strip()

    def to_dict(self) -> dict[str, Any]:
        return {
            "task_id": self.task_id,
            "prompt": self.prompt,
            "role": self.role,
            "allow_write": self.allow_write,
            "max_steps": self.max_steps,
        }

    def __repr__(self) -> str:
        return (
            f"SubAgentTask(task_id={self.task_id!r}, role={self.role!r}, "
            f"allow_write={self.allow_write}, max_steps={self.max_steps}, "
            f"prompt={_preview_text(self.prompt, 40)!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, SubAgentTask):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class SubAgentResult:
    """单次 SubAgent 执行结果，包含输出、错误状态、耗时与子代理 Token 用量。"""

    def __init__(
        self,
        task_id: str,
        role: str,
        allow_write: bool,
        success: bool,
        output: str,
        error: str = "",
        duration_ms: int = 0,
        usage: SessionUsage | None = None,
    ) -> None:
        self.task_id = task_id
        self.role = role
        self.allow_write = allow_write
        self.success = bool(success)
        self.output = output
        self.error = error
        self.duration_ms = int(duration_ms)
        self.usage = SessionUsage.from_dict(usage.to_dict()) if usage is not None else SessionUsage()

    def to_dict(self) -> dict[str, Any]:
        return {
            "task_id": self.task_id,
            "role": self.role,
            "allow_write": self.allow_write,
            "success": self.success,
            "output": self.output,
            "error": self.error,
            "duration_ms": self.duration_ms,
            "usage": self.usage.to_dict(),
        }

    def __repr__(self) -> str:
        return (
            f"SubAgentResult(task_id={self.task_id!r}, role={self.role!r}, "
            f"success={self.success}, duration_ms={self.duration_ms}, "
            f"tokens={self.usage.total_tokens})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, SubAgentResult):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class TaskRecord:
    """记录最近执行的 SubAgent 任务元数据，供 /tasks 命令展示。"""

    def __init__(
        self,
        task_id: str,
        role: str,
        prompt_preview: str,
        allow_write: bool,
        status: str,
        started_at: str,
        finished_at: str = "",
        duration_ms: int = 0,
        total_tokens: int = 0,
        summary: str = "",
        error: str = "",
    ) -> None:
        self.task_id = task_id
        self.role = role
        self.prompt_preview = prompt_preview
        self.allow_write = allow_write
        self.status = status
        self.started_at = started_at
        self.finished_at = finished_at
        self.duration_ms = int(duration_ms)
        self.total_tokens = int(total_tokens)
        self.summary = summary
        self.error = error

    def to_dict(self) -> dict[str, Any]:
        return {
            "task_id": self.task_id,
            "role": self.role,
            "prompt_preview": self.prompt_preview,
            "allow_write": self.allow_write,
            "status": self.status,
            "started_at": self.started_at,
            "finished_at": self.finished_at,
            "duration_ms": self.duration_ms,
            "total_tokens": self.total_tokens,
            "summary": self.summary,
            "error": self.error,
        }

    def __repr__(self) -> str:
        return (
            f"TaskRecord(task_id={self.task_id!r}, role={self.role!r}, "
            f"status={self.status!r}, duration_ms={self.duration_ms}, "
            f"total_tokens={self.total_tokens})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, TaskRecord):
            return NotImplemented
        return self.to_dict() == other.to_dict()


def _make_child_session_id(parent_session_id: str, task_id: str) -> str:
    prefix = "".join(ch if (ch.isalnum() or ch in "._-") else "-" for ch in (parent_session_id or "parent"))
    suffix = "".join(ch if (ch.isalnum() or ch in "._-") else "-" for ch in task_id)
    max_prefix = max(1, 64 - len(suffix) - 1)
    combined = f"{prefix[:max_prefix]}-{suffix}"
    return combined[:64]


class SubAgentRunner:
    """运行隔离的子 Agent：独立历史、角色系统提示、受限工具白名单、防递归与线程安全 Token 汇总。"""

    def __init__(
        self,
        protocol: str,
        complete: CompleteFn,
        workspace_root: str | Path = ".",
        approver: Approver | None = None,
        audit_logger: AuditLogger | None = None,
        model: str = "",
        parent_session_id: str = "",
        parent_session_id_provider: Callable[[], str] | None = None,
        parent_usage: SessionUsage | None = None,
        event_bus: EventBus | None = None,
        hook_registry: HookRegistry | None = None,
        client: Client | None = None,
        complete_factory: ChildCompleteFactory | None = None,
        history_limit: int = DEFAULT_TASK_HISTORY_LIMIT,
    ) -> None:
        if history_limit < 1:
            raise ValueError("history_limit 必须大于等于 1")
        self.protocol = protocol
        self.complete = complete
        self.workspace_root = resolve_workspace_root(workspace_root)
        self.approver = approver
        self.audit_logger = audit_logger
        self.model = model
        self._parent_session_id = parent_session_id
        self._parent_session_id_provider = parent_session_id_provider
        self.parent_usage = parent_usage
        self.event_bus = event_bus if event_bus is not None else EventBus()
        self.hook_registry = hook_registry if hook_registry is not None else HookRegistry()
        # 若未显式传入 client，自动检测 complete 是否为 Client.complete 绑定方法，便于派生子客户端。
        bound_self = getattr(complete, "__self__", None)
        self.client: Client | None = client if client is not None else (
            bound_self if isinstance(bound_self, Client) else None
        )
        self.complete_factory = complete_factory
        self._lock = threading.Lock()
        self._seq = 0
        self._records: deque[TaskRecord] = deque(maxlen=history_limit)

    @classmethod
    def from_agent(
        cls,
        agent: Agent,
        client: Client | None = None,
        complete_factory: ChildCompleteFactory | None = None,
    ) -> "SubAgentRunner":
        """从现有父 Agent 一键构建共享 EventBus / HookRegistry / SessionUsage / Approver 的 SubAgentRunner。"""
        return cls(
            protocol=agent.protocol,
            complete=agent.complete,
            workspace_root=agent.workspace_root,
            approver=agent.approver,
            audit_logger=agent.audit_logger,
            model=agent.model,
            parent_session_id_provider=lambda: agent.session_id,
            parent_usage=agent.usage,
            event_bus=agent.event_bus,
            hook_registry=agent.hook_registry,
            client=client,
            complete_factory=complete_factory,
        )

    def _current_parent_session_id(self) -> str:
        if self._parent_session_id_provider is not None:
            return self._parent_session_id_provider()
        return self._parent_session_id

    def _allocate_task_id(self, requested: str) -> str:
        if requested:
            return requested
        with self._lock:
            self._seq += 1
            seq = self._seq
        return f"sub-{seq}-{secrets.token_hex(2)}"

    def run(self, task: SubAgentTask) -> SubAgentResult:
        """同步执行单个隔离的子 Agent 任务（可安全被多个工作线程并发调用）。"""
        task_id = self._allocate_task_id(task.task_id)
        parent_sid = self._current_parent_session_id()
        child_sid = _make_child_session_id(parent_sid, task_id)
        started_at_iso = utc_now_iso()
        started_mono = time.monotonic()

        # 权限与防递归边界：子代理永不拥有 delegate_task / run_parallel_tasks；默认仅开放 3 个只读工具。
        allowed_tools = WORKSPACE_TOOL_NAMES if task.allow_write else READ_ONLY_TOOL_NAMES
        child_plugin_manager = PluginManager(
            event_bus=self.event_bus,
            hook_registry=self.hook_registry,
            allowed_tools=allowed_tools,
        )
        role_prompt = build_subagent_system_prompt(task.role, task.allow_write)
        child_specs = child_plugin_manager.all_tool_specs()

        if self.complete_factory is not None:
            child_complete = self.complete_factory(role_prompt, child_specs)
        elif self.client is not None:
            child_client = self.client.fork(system_prompt=role_prompt, tool_specs=child_specs)
            child_complete = child_client.complete
        else:
            child_complete = self.complete

        child_agent = Agent(
            protocol=self.protocol,
            complete=child_complete,
            workspace_root=self.workspace_root,
            # 只读模式下 approver=None；allow_write=True 时复用父 Agent 的 approver（为 None 时仍 fail-closed）。
            approver=self.approver if task.allow_write else None,
            audit_logger=self.audit_logger,
            model=self.model,
            session_id=child_sid,
            session_store=None,
            plugin_manager=child_plugin_manager,
            max_steps=task.max_steps,
            system_prompt=role_prompt,
        )

        prompt_preview = _preview_text(task.prompt, 80)
        self.event_bus.emit(
            EVENT_SUBAGENT_START,
            session_id=parent_sid,
            step=0,
            data={
                "task_id": task_id,
                "child_session_id": child_sid,
                "role": task.role,
                "allow_write": task.allow_write,
                "max_steps": task.max_steps,
                "prompt_preview": prompt_preview,
            },
        )

        success = False
        output = ""
        error_text = ""
        try:
            output = child_agent.send(task.prompt)
            success = True
        except Exception as exc:  # noqa: BLE001
            error_text = str(exc)
            success = False

        duration_ms = int((time.monotonic() - started_mono) * 1000)
        finished_at_iso = utc_now_iso()
        child_usage = SessionUsage.from_dict(child_agent.usage.to_dict())
        if self.parent_usage is not None and child_usage.requests > 0:
            self.parent_usage.merge(child_usage)

        record = TaskRecord(
            task_id=task_id,
            role=task.role,
            prompt_preview=prompt_preview,
            allow_write=task.allow_write,
            status="completed" if success else "failed",
            started_at=started_at_iso,
            finished_at=finished_at_iso,
            duration_ms=duration_ms,
            total_tokens=child_usage.total_tokens,
            summary=_preview_text(output, 100) if success else "",
            error=error_text,
        )
        with self._lock:
            self._records.append(record)

        self.event_bus.emit(
            EVENT_SUBAGENT_END,
            session_id=parent_sid,
            step=0,
            data={
                "task_id": task_id,
                "child_session_id": child_sid,
                "role": task.role,
                "allow_write": task.allow_write,
                "success": success,
                "duration_ms": duration_ms,
                "requests": child_usage.requests,
                "total_tokens": child_usage.total_tokens,
                "error": error_text,
            },
        )

        return SubAgentResult(
            task_id=task_id,
            role=task.role,
            allow_write=task.allow_write,
            success=success,
            output=output,
            error=error_text,
            duration_ms=duration_ms,
            usage=child_usage,
        )

    def recent_tasks(self, limit: int = 20) -> list[TaskRecord]:
        if limit <= 0:
            return []
        with self._lock:
            items = list(self._records)
        return copy.deepcopy(items[-limit:])

    def __repr__(self) -> str:
        return (
            f"SubAgentRunner(protocol={self.protocol!r}, model={self.model!r}, "
            f"workspace_root={str(self.workspace_root)!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, SubAgentRunner):
            return NotImplemented
        return (
            self.protocol == other.protocol
            and self.model == other.model
            and self.workspace_root == other.workspace_root
        )


class TaskScheduler:
    """有界并发任务调度器（对应 Java ExecutorService + FixedThreadPool）：保序输出与兄弟错误隔离。"""

    def __init__(
        self,
        runner: SubAgentRunner,
        max_concurrency: int = DEFAULT_MAX_CONCURRENCY,
    ) -> None:
        if not _is_strict_int(max_concurrency) or max_concurrency < 1:
            raise ValueError("max_concurrency 必须是大于等于 1 的整数")
        self.runner = runner
        self.max_concurrency = min(max_concurrency, MAX_ALLOWED_CONCURRENCY)

    def run_single(self, task: SubAgentTask) -> SubAgentResult:
        return self.runner.run(task)

    def run_parallel(
        self,
        tasks: list[SubAgentTask],
        max_concurrency: int | None = None,
    ) -> list[SubAgentResult]:
        """按有界线程池并发执行多个子任务：严格保留输入顺序，单个失败绝不影响兄弟任务。"""
        if not tasks:
            return []
        if max_concurrency is not None:
            if not _is_strict_int(max_concurrency) or max_concurrency < 1:
                raise ValueError("max_concurrency 必须是大于等于 1 的整数")
            requested = min(max_concurrency, MAX_ALLOWED_CONCURRENCY)
            limit = min(requested, self.max_concurrency)
        else:
            limit = self.max_concurrency
        worker_count = max(1, min(limit, len(tasks)))

        results: list[SubAgentResult | None] = [None] * len(tasks)
        with ThreadPoolExecutor(max_workers=worker_count, thread_name_prefix="subagent") as pool:
            future_pairs = [(index, task, pool.submit(self.runner.run, task)) for index, task in enumerate(tasks)]
            for index, task, future in future_pairs:
                try:
                    results[index] = future.result()
                except Exception as exc:  # noqa: BLE001
                    results[index] = SubAgentResult(
                        task_id=task.task_id or f"sub-err-{index + 1}",
                        role=task.role,
                        allow_write=task.allow_write,
                        success=False,
                        output="",
                        error=str(exc),
                        duration_ms=0,
                    )
        return [item for item in results if item is not None]

    def recent_tasks(self, limit: int = 20) -> list[TaskRecord]:
        return self.runner.recent_tasks(limit=limit)

    def format_tasks_lines(self, limit: int = 20) -> list[str]:
        """生成适合 /tasks 命令展示的最近 SubAgent 运行记录。"""
        records = self.recent_tasks(limit=limit)
        if not records:
            return [f"暂无 SubAgent 任务记录（当前并发上限：{self.max_concurrency}）。"]
        lines: list[str] = [f"最近 {len(records)} 条 SubAgent 任务记录（并发上限：{self.max_concurrency}）："]
        for rec in records:
            mode = "rw" if rec.allow_write else "ro"
            detail = rec.error if rec.status == "failed" else rec.summary
            lines.append(
                f"- {rec.task_id} [{rec.status}] role={rec.role} ({mode}) | "
                f"{rec.total_tokens} tok | {rec.duration_ms} ms | {rec.prompt_preview}"
                + (f" -> {detail}" if detail else "")
            )
        return lines

    def __repr__(self) -> str:
        return f"TaskScheduler(max_concurrency={self.max_concurrency}, runner={self.runner!r})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, TaskScheduler):
            return NotImplemented
        return self.max_concurrency == other.max_concurrency and self.runner == other.runner


def _parse_task_dict(raw: Any) -> SubAgentTask:
    if not isinstance(raw, dict):
        raise ValueError("任务定义必须是 JSON 对象")
    allowed_keys = {"prompt", "role", "allow_write", "max_steps", "task_id"}
    unknown = set(raw) - allowed_keys
    if unknown:
        raise ValueError(f"任务包含不支持的字段：{sorted(unknown)}")
    return SubAgentTask(
        prompt=raw.get("prompt", ""),
        role=raw.get("role", ROLE_RESEARCH),
        allow_write=raw.get("allow_write", False),
        max_steps=raw.get("max_steps", DEFAULT_SUBAGENT_MAX_STEPS),
        task_id=str(raw.get("task_id", "")),
    )


class SubAgentPlugin(AgentPlugin):
    """内置编排插件（subagent-orchestrator）：向主 Agent 暴露 delegate_task 与 run_parallel_tasks。"""

    def __init__(self, scheduler: TaskScheduler) -> None:
        super().__init__(
            name="subagent-orchestrator",
            description=(
                f"提供 SubAgent 单任务委派（delegate_task）与有界并发调度（run_parallel_tasks，"
                f"并发上限 {scheduler.max_concurrency}）"
            ),
        )
        self.scheduler = scheduler

    def _handle_delegate_task(self, args: dict[str, Any], _workspace_root: Path) -> tuple[str, bool]:
        try:
            task = _parse_task_dict(args)
        except ValueError as exc:
            return f"参数无效：{exc}", True
        result = self.scheduler.run_single(task)
        return json.dumps(result.to_dict(), ensure_ascii=False), not result.success

    def _handle_run_parallel_tasks(self, args: dict[str, Any], _workspace_root: Path) -> tuple[str, bool]:
        if set(args) - {"tasks", "max_concurrency"} or "tasks" not in args:
            return "参数无效：run_parallel_tasks 需要 tasks 数组，并可选 max_concurrency", True
        raw_tasks = args["tasks"]
        if not isinstance(raw_tasks, list) or not raw_tasks:
            return "参数无效：tasks 必须是非空数组", True
        req_concurrency = args.get("max_concurrency")
        if req_concurrency is not None and (not _is_strict_int(req_concurrency) or req_concurrency < 1):
            return "参数无效：max_concurrency 必须是大于等于 1 的整数", True

        parsed_tasks: list[SubAgentTask] = []
        try:
            for item in raw_tasks:
                parsed_tasks.append(_parse_task_dict(item))
        except ValueError as exc:
            return f"参数无效：{exc}", True

        results = self.scheduler.run_parallel(parsed_tasks, max_concurrency=req_concurrency)
        succeeded = sum(1 for item in results if item.success)
        failed = len(results) - succeeded
        payload = {
            "total": len(results),
            "succeeded": succeeded,
            "failed": failed,
            "results": [item.to_dict() for item in results],
        }
        return json.dumps(payload, ensure_ascii=False), succeeded == 0

    def register(self, ctx: PluginContext) -> None:
        delegate_spec = ToolSpec(
            name="delegate_task",
            description="委派一个隔离的子代理（SubAgent）完成独立子任务，默认只读且禁止递归委派。",
            schema={
                "type": "object",
                "required": ["prompt"],
                "properties": {
                    "prompt": {"type": "string", "description": "交给子代理执行的具体任务说明"},
                    "role": {
                        "type": "string",
                        "enum": list(VALID_SUBAGENT_ROLES),
                        "description": "子代理角色：research / reviewer / implementer（默认 research）",
                    },
                    "allow_write": {
                        "type": "boolean",
                        "description": "是否允许子代理使用写入与命令工具（默认 false）",
                    },
                    "max_steps": {
                        "type": "integer",
                        "minimum": 1,
                        "maximum": MAX_SUBAGENT_MAX_STEPS,
                        "description": f"子代理最大推理步数（默认 {DEFAULT_SUBAGENT_MAX_STEPS}，上限 {MAX_SUBAGENT_MAX_STEPS}）",
                    },
                },
                "additionalProperties": False,
            },
            risk=RISK_READ_ONLY,
        )

        parallel_spec = ToolSpec(
            name="run_parallel_tasks",
            description="以有界并发度并行调度多个隔离的 SubAgent 子任务，按原顺序返回每个任务的结果。",
            schema={
                "type": "object",
                "required": ["tasks"],
                "properties": {
                    "tasks": {
                        "type": "array",
                        "minItems": 1,
                        "items": {
                            "type": "object",
                            "required": ["prompt"],
                            "properties": {
                                "prompt": {"type": "string", "description": "子任务说明"},
                                "role": {
                                    "type": "string",
                                    "enum": list(VALID_SUBAGENT_ROLES),
                                    "description": "子代理角色（默认 research）",
                                },
                                "allow_write": {
                                    "type": "boolean",
                                    "description": "是否允许写入与命令工具（默认 false）",
                                },
                                "max_steps": {
                                    "type": "integer",
                                    "minimum": 1,
                                    "maximum": MAX_SUBAGENT_MAX_STEPS,
                                    "description": (
                                        f"子代理最大步数（默认 {DEFAULT_SUBAGENT_MAX_STEPS}，"
                                        f"上限 {MAX_SUBAGENT_MAX_STEPS}）"
                                    ),
                                },
                            },
                            "additionalProperties": False,
                        },
                        "description": "要并行执行的子任务列表",
                    },
                    "max_concurrency": {
                        "type": "integer",
                        "minimum": 1,
                        "maximum": MAX_ALLOWED_CONCURRENCY,
                        "description": f"本次并发上限（默认使用调度器配置，最高 {MAX_ALLOWED_CONCURRENCY}）",
                    },
                },
                "additionalProperties": False,
            },
            risk=RISK_READ_ONLY,
        )

        ctx.register_tool(delegate_spec, self._handle_delegate_task)
        ctx.register_tool(parallel_spec, self._handle_run_parallel_tasks)
