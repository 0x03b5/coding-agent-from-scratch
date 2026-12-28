"""Stage 5 前置/后置 Hook 管道与外部声明式 Shell Hook 加载器（.agent/hooks.json / --hooks）。"""

from collections.abc import Callable
import copy
import json
from pathlib import Path
import subprocess
import threading
from typing import Any

DEFAULT_HOOK_TIMEOUT_SECONDS = 5
DEFAULT_HOOKS_RELATIVE_PATH = Path(".agent") / "hooks.json"


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


class ToolHookContext:
    """传给 before_tool Hook 的上下文对象（对应 Java 的 ToolHookContext DTO）。"""

    def __init__(
        self,
        session_id: str,
        step: int,
        tool_name: str,
        risk: str,
        args: dict[str, Any],
    ) -> None:
        self.session_id = session_id
        self.step = step
        self.tool_name = tool_name
        self.risk = risk
        self.args: dict[str, Any] = copy.deepcopy(args)

    def to_dict(self) -> dict[str, Any]:
        return {
            "session_id": self.session_id,
            "step": self.step,
            "tool_name": self.tool_name,
            "risk": self.risk,
            "args": copy.deepcopy(self.args),
        }

    def __repr__(self) -> str:
        return (
            f"ToolHookContext(session_id={self.session_id!r}, step={self.step}, "
            f"tool_name={self.tool_name!r}, risk={self.risk!r}, args={self.args!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, ToolHookContext):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class ToolAfterContext:
    """传给 after_tool Hook 的上下文对象，包含原始输出、错误标记与执行耗时。"""

    def __init__(
        self,
        session_id: str,
        step: int,
        tool_name: str,
        risk: str,
        args: dict[str, Any],
        output: str,
        error: bool,
        duration_ms: int,
    ) -> None:
        self.session_id = session_id
        self.step = step
        self.tool_name = tool_name
        self.risk = risk
        self.args: dict[str, Any] = copy.deepcopy(args)
        self.output = output
        self.error = error
        self.duration_ms = duration_ms

    def to_dict(self) -> dict[str, Any]:
        return {
            "session_id": self.session_id,
            "step": self.step,
            "tool_name": self.tool_name,
            "risk": self.risk,
            "args": copy.deepcopy(self.args),
            "output": self.output,
            "error": self.error,
            "duration_ms": self.duration_ms,
        }

    def __repr__(self) -> str:
        return (
            f"ToolAfterContext(session_id={self.session_id!r}, step={self.step}, "
            f"tool_name={self.tool_name!r}, risk={self.risk!r}, error={self.error}, "
            f"duration_ms={self.duration_ms})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, ToolAfterContext):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class HookDecision:
    """before_tool Hook 的执行决策：放行（可携带修改后的 args）或拦截（附带 reason）。"""

    def __init__(
        self,
        blocked: bool = False,
        reason: str = "",
        args: dict[str, Any] | None = None,
    ) -> None:
        self.blocked = blocked
        self.reason = reason
        self.args: dict[str, Any] | None = copy.deepcopy(args) if args is not None else None

    @classmethod
    def allow(cls, args: dict[str, Any] | None = None) -> "HookDecision":
        return cls(blocked=False, reason="", args=args)

    @classmethod
    def block(cls, reason: str) -> "HookDecision":
        return cls(blocked=True, reason=reason, args=None)

    def __repr__(self) -> str:
        return f"HookDecision(blocked={self.blocked}, reason={self.reason!r}, args={self.args!r})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, HookDecision):
            return NotImplemented
        return self.blocked == other.blocked and self.reason == other.reason and self.args == other.args


# 类似 Java 的函数式接口：before_tool 返回 HookDecision，after_tool 返回新输出字符串或 None（表示不改写）。
BeforeToolHook = Callable[[ToolHookContext], HookDecision | None]
AfterToolHook = Callable[[ToolAfterContext], str | None]


class HookRegistry:
    """集中管理所有 before_tool / after_tool 钩子，并按注册顺序串联执行（线程安全，类似 Servlet Filter Chain）。"""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._before_tool: list[tuple[str, BeforeToolHook]] = []
        self._after_tool: list[tuple[str, AfterToolHook]] = []

    def add_before_tool(self, hook: BeforeToolHook, name: str = "") -> None:
        with self._lock:
            self._before_tool.append((name or "before_tool", hook))

    def add_after_tool(self, hook: AfterToolHook, name: str = "") -> None:
        with self._lock:
            self._after_tool.append((name or "after_tool", hook))

    @property
    def before_tool_count(self) -> int:
        with self._lock:
            return len(self._before_tool)

    @property
    def after_tool_count(self) -> int:
        with self._lock:
            return len(self._after_tool)

    def run_before_tool(self, ctx: ToolHookContext) -> HookDecision:
        """依次执行所有 before_tool 钩子：允许修改 args 并向后传递，任一钩子拦截即短路返回。"""
        current_args = copy.deepcopy(ctx.args)
        with self._lock:
            hooks = list(self._before_tool)
        for _name, hook in hooks:
            step_ctx = ToolHookContext(
                session_id=ctx.session_id,
                step=ctx.step,
                tool_name=ctx.tool_name,
                risk=ctx.risk,
                args=current_args,
            )
            decision = hook(step_ctx)
            if decision is None:
                continue
            if decision.blocked:
                return HookDecision.block(decision.reason or "被 Hook 拦截")
            if decision.args is not None:
                current_args = copy.deepcopy(decision.args)
        return HookDecision.allow(args=current_args)

    def run_after_tool(self, ctx: ToolAfterContext) -> str:
        """依次执行所有 after_tool 钩子，允许对工具输出做审计、脱敏或改写。"""
        current_output = ctx.output
        with self._lock:
            hooks = list(self._after_tool)
        for _name, hook in hooks:
            step_ctx = ToolAfterContext(
                session_id=ctx.session_id,
                step=ctx.step,
                tool_name=ctx.tool_name,
                risk=ctx.risk,
                args=ctx.args,
                output=current_output,
                error=ctx.error,
                duration_ms=ctx.duration_ms,
            )
            transformed = hook(step_ctx)
            if transformed is not None:
                current_output = transformed
        return current_output

    def __repr__(self) -> str:
        with self._lock:
            before_count = len(self._before_tool)
            after_count = len(self._after_tool)
        return f"HookRegistry(before_tool={before_count}, after_tool={after_count})"


class ShellHookRule:
    """从 .agent/hooks.json 解析出的单条外部声明式 Shell Hook 规则。"""

    def __init__(
        self,
        event: str,
        matcher: str,
        command: str,
        timeout_seconds: int = DEFAULT_HOOK_TIMEOUT_SECONDS,
    ) -> None:
        if event not in ("before_tool", "after_tool"):
            raise ValueError(f"不支持的 Hook 事件类型：{event!r}")
        if not isinstance(matcher, str) or not matcher.strip():
            raise ValueError("Hook matcher 必须是非空字符串")
        if not isinstance(command, str) or not command.strip():
            raise ValueError("Hook command 必须是非空字符串")
        if not _is_strict_int(timeout_seconds) or timeout_seconds < 1:
            raise ValueError("Hook timeout_seconds 必须是大于等于 1 的整数")
        self.event = event
        self.matcher = matcher.strip()
        self.command = command
        self.timeout_seconds = timeout_seconds

    def matches(self, tool_name: str) -> bool:
        """支持精确匹配工具名或通配符 *。"""
        return self.matcher == "*" or self.matcher == tool_name

    def to_dict(self) -> dict[str, Any]:
        return {
            "event": self.event,
            "matcher": self.matcher,
            "command": self.command,
            "timeout_seconds": self.timeout_seconds,
        }

    def __repr__(self) -> str:
        return (
            f"ShellHookRule(event={self.event!r}, matcher={self.matcher!r}, "
            f"command={self.command!r}, timeout_seconds={self.timeout_seconds})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, ShellHookRule):
            return NotImplemented
        return self.to_dict() == other.to_dict()


def load_shell_hook_rules(path: str | Path) -> list[ShellHookRule]:
    """解析声明式 Hook JSON 配置文件，返回所有合法的 ShellHookRule。"""
    hook_file = Path(path)
    if not hook_file.exists() or not hook_file.is_file():
        raise FileNotFoundError(f"Hook 配置文件不存在：{hook_file}")
    raw = json.loads(hook_file.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError("Hook 配置文件顶层必须是 JSON 对象")

    rules: list[ShellHookRule] = []
    for event_key in ("before_tool", "after_tool"):
        entries = raw.get(event_key, [])
        if entries is None:
            continue
        if not isinstance(entries, list):
            raise ValueError(f"Hook 配置字段 {event_key} 必须是数组")
        for index, item in enumerate(entries):
            if not isinstance(item, dict):
                raise ValueError(f"Hook 配置 {event_key}[{index}] 必须是 JSON 对象")
            rules.append(
                ShellHookRule(
                    event=event_key,
                    matcher=str(item.get("matcher", "")),
                    command=str(item.get("command", "")),
                    timeout_seconds=item.get("timeout_seconds", DEFAULT_HOOK_TIMEOUT_SECONDS),
                )
            )
    return rules


def _parse_json_object(raw_stdout: str) -> dict[str, Any] | None:
    text = raw_stdout.strip()
    if not text:
        return None
    try:
        parsed = json.loads(text)
    except json.JSONDecodeError:
        return None
    return parsed if isinstance(parsed, dict) else None


def _run_shell_hook_command(
    rule: ShellHookRule,
    payload: dict[str, Any],
    workspace_root: Path,
) -> subprocess.CompletedProcess[str] | None:
    """在 workspace_root 下执行外部 Hook 命令并通过 stdin 传递 JSON；超时或执行异常时 fail-open 返回 None。"""
    stdin_text = json.dumps(payload, ensure_ascii=False)
    try:
        return subprocess.run(
            rule.command,
            shell=True,
            cwd=workspace_root,
            input=stdin_text,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=rule.timeout_seconds,
        )
    except (subprocess.TimeoutExpired, OSError):
        return None


def _make_before_shell_hook(rule: ShellHookRule, workspace_root: Path) -> BeforeToolHook:
    def run_hook(ctx: ToolHookContext) -> HookDecision:
        if not rule.matches(ctx.tool_name):
            return HookDecision.allow()
        payload: dict[str, Any] = {
            "event": "before_tool",
            "session_id": ctx.session_id,
            "step": ctx.step,
            "tool_name": ctx.tool_name,
            "risk": ctx.risk,
            "args": ctx.args,
        }
        completed = _run_shell_hook_command(rule, payload, workspace_root)
        if completed is None:
            # 超时或启动失败时 fail-open，避免外部脚本问题把整个 Agent 卡死。
            return HookDecision.allow()
        if completed.returncode == 2:
            reason = completed.stderr.strip() or completed.stdout.strip() or "外部 Hook 拦截（退出码 2）"
            return HookDecision.block(reason)
        if completed.returncode == 0:
            parsed = _parse_json_object(completed.stdout)
            if parsed is not None:
                if parsed.get("decision") == "block":
                    reason = str(parsed.get("reason") or "外部 Hook 返回 decision=block")
                    return HookDecision.block(reason)
                if isinstance(parsed.get("args"), dict):
                    return HookDecision.allow(args=parsed["args"])
            return HookDecision.allow()
        # 其他非零退出码视为外部脚本自身故障，遵循 fail-open 放行。
        return HookDecision.allow()

    return run_hook


def _make_after_shell_hook(rule: ShellHookRule, workspace_root: Path) -> AfterToolHook:
    def run_hook(ctx: ToolAfterContext) -> str | None:
        if not rule.matches(ctx.tool_name):
            return None
        payload: dict[str, Any] = {
            "event": "after_tool",
            "session_id": ctx.session_id,
            "step": ctx.step,
            "tool_name": ctx.tool_name,
            "risk": ctx.risk,
            "args": ctx.args,
            "output": ctx.output,
            "error": ctx.error,
        }
        completed = _run_shell_hook_command(rule, payload, workspace_root)
        if completed is None or completed.returncode != 0:
            return None
        parsed = _parse_json_object(completed.stdout)
        if parsed is not None and isinstance(parsed.get("output"), str):
            return parsed["output"]
        return None

    return run_hook


def register_shell_hooks(
    registry: HookRegistry,
    rules: list[ShellHookRule],
    workspace_root: str | Path,
) -> int:
    """将解析好的外部 ShellHookRule 注册到 HookRegistry，返回成功注册的规则数。"""
    root = Path(workspace_root).resolve()
    count = 0
    for rule in rules:
        label = f"shell-hook:{rule.event}:{rule.matcher}"
        if rule.event == "before_tool":
            registry.add_before_tool(_make_before_shell_hook(rule, root), name=label)
        else:
            registry.add_after_tool(_make_after_shell_hook(rule, root), name=label)
        count += 1
    return count


def load_and_register_shell_hooks(
    registry: HookRegistry,
    workspace_root: str | Path,
    hooks_path: str | Path | None = None,
) -> tuple[Path | None, int]:
    """自动加载 <workspace_root>/.agent/hooks.json 或显式指定的 --hooks 配置文件并注册。"""
    root = Path(workspace_root).resolve()
    if hooks_path is not None and str(hooks_path).strip():
        target = Path(hooks_path)
        rules = load_shell_hook_rules(target)
        return target.resolve(), register_shell_hooks(registry, rules, root)

    default_file = root / DEFAULT_HOOKS_RELATIVE_PATH
    if not default_file.exists() or not default_file.is_file():
        return None, 0
    rules = load_shell_hook_rules(default_file)
    return default_file, register_shell_hooks(registry, rules, root)
