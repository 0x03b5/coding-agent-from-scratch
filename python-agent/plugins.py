"""Stage 5 插件机制与内置插件（SafetyGuardPlugin、SecretRedactorPlugin、ConsoleTracerPlugin）。"""

from collections.abc import Callable
from pathlib import Path
import re
import sys
from typing import Any

from events import AgentEvent, EventBus, EventListener, Unsubscribe, format_event_line
from hooks import AfterToolHook, BeforeToolHook, HookDecision, HookRegistry, ToolAfterContext, ToolHookContext
from tools import TOOL_SPECS, ToolSpec, execute_tool as execute_builtin_tool, get_tool_spec as get_builtin_tool_spec

# 插件自定义工具处理函数签名，与内置工具执行器保持一致：(args, workspace_root) -> (output, error)。
ToolHandler = Callable[[dict[str, Any], Path], tuple[str, bool]]


class AgentPlugin:
    """插件基类（类似 Java 的 AgentPlugin 接口），子类只需实现 register(ctx)。"""

    def __init__(self, name: str, description: str) -> None:
        if not name or not name.strip():
            raise ValueError("插件名称不能为空")
        self.name = name.strip()
        self.description = description

    def register(self, ctx: "PluginContext") -> None:
        raise NotImplementedError("插件必须实现 register(ctx) 方法")

    def __repr__(self) -> str:
        return f"{self.__class__.__name__}(name={self.name!r}, description={self.description!r})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, AgentPlugin):
            return NotImplemented
        return self.name == other.name and self.description == other.description


class PluginRecord:
    """记录单个已加载插件及其注册的扩展项统计，便于 /plugins 展示。"""

    def __init__(
        self,
        plugin: AgentPlugin,
        tool_names: list[str] | None = None,
        before_hooks: int = 0,
        after_hooks: int = 0,
        listeners: int = 0,
    ) -> None:
        self.plugin = plugin
        self.tool_names: list[str] = list(tool_names) if tool_names is not None else []
        self.before_hooks = before_hooks
        self.after_hooks = after_hooks
        self.listeners = listeners

    def __repr__(self) -> str:
        return (
            f"PluginRecord(name={self.plugin.name!r}, tools={self.tool_names!r}, "
            f"before_hooks={self.before_hooks}, after_hooks={self.after_hooks}, listeners={self.listeners})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, PluginRecord):
            return NotImplemented
        return (
            self.plugin == other.plugin
            and self.tool_names == other.tool_names
            and self.before_hooks == other.before_hooks
            and self.after_hooks == other.after_hooks
            and self.listeners == other.listeners
        )


class PluginContext:
    """传给 plugin.register(ctx) 的受控注册上下文，统一接入工具、事件总线与 Hook 管道。"""

    def __init__(self, manager: "PluginManager", record: PluginRecord) -> None:
        self._manager = manager
        self._record = record

    def register_tool(self, spec: ToolSpec, handler: ToolHandler) -> None:
        """注册插件自定义工具，动态追加到三种协议发送给模型的工具列表中。"""
        self._manager._register_custom_tool(spec, handler)
        self._record.tool_names.append(spec.name)

    def on_event(self, listener: EventListener) -> Unsubscribe:
        """订阅 EventBus 生命周期事件。"""
        self._record.listeners += 1
        return self._manager.event_bus.subscribe(listener)

    def add_before_tool_hook(self, hook: BeforeToolHook) -> None:
        """注册前置工具 Hook（在审批和工具执行前运行）。"""
        self._record.before_hooks += 1
        self._manager.hook_registry.add_before_tool(hook, name=f"plugin:{self._record.plugin.name}:before")

    def add_after_tool_hook(self, hook: AfterToolHook) -> None:
        """注册后置工具 Hook（在工具输出返回给模型前运行）。"""
        self._record.after_hooks += 1
        self._manager.hook_registry.add_after_tool(hook, name=f"plugin:{self._record.plugin.name}:after")


class PluginManager:
    """插件管理器：协调 EventBus、HookRegistry 与插件自定义工具注册表（支持工具白名单隔离）。"""

    def __init__(
        self,
        event_bus: EventBus | None = None,
        hook_registry: HookRegistry | None = None,
        allowed_tools: set[str] | frozenset[str] | None = None,
    ) -> None:
        self.event_bus = event_bus if event_bus is not None else EventBus()
        self.hook_registry = hook_registry if hook_registry is not None else HookRegistry()
        # 当 allowed_tools 非 None 时，仅允许白名单内的工具暴露和执行（用于 SubAgent 只读/防递归隔离）。
        self._allowed_tools: frozenset[str] | None = (
            frozenset(allowed_tools) if allowed_tools is not None else None
        )
        self._records: list[PluginRecord] = []
        self._plugin_names: set[str] = set()
        self._custom_tools: dict[str, tuple[ToolSpec, ToolHandler]] = {}

    def is_tool_allowed(self, name: str) -> bool:
        if self._allowed_tools is None:
            return True
        return name in self._allowed_tools

    def _register_custom_tool(self, spec: ToolSpec, handler: ToolHandler) -> None:
        if not spec.name or not spec.name.strip():
            raise ValueError("工具名称不能为空")
        if get_builtin_tool_spec(spec.name) is not None or spec.name in self._custom_tools:
            raise ValueError(f"工具名冲突，已存在同名工具：{spec.name}")
        self._custom_tools[spec.name] = (spec, handler)

    def register(self, plugin: AgentPlugin) -> None:
        """加载并初始化一个插件（禁止同名重复注册）。"""
        if plugin.name in self._plugin_names:
            raise ValueError(f"插件已注册：{plugin.name}")
        record = PluginRecord(plugin)
        ctx = PluginContext(self, record)
        plugin.register(ctx)
        self._plugin_names.add(plugin.name)
        self._records.append(record)

    def list_plugins(self) -> list[AgentPlugin]:
        return [rec.plugin for rec in self._records]

    def list_plugin_records(self) -> list[PluginRecord]:
        return list(self._records)

    def custom_tool_specs(self) -> list[ToolSpec]:
        return [spec for spec, _handler in self._custom_tools.values() if self.is_tool_allowed(spec.name)]

    def all_tool_specs(self) -> list[ToolSpec]:
        """返回内置 6 工具 + 全部插件自定义工具（受 allowed_tools 白名单约束），供 Client 同步发送给模型。"""
        combined = list(TOOL_SPECS) + [spec for spec, _handler in self._custom_tools.values()]
        if self._allowed_tools is None:
            return combined
        return [spec for spec in combined if spec.name in self._allowed_tools]

    def get_tool_spec(self, name: str) -> ToolSpec | None:
        if not self.is_tool_allowed(name):
            return None
        builtin = get_builtin_tool_spec(name)
        if builtin is not None:
            return builtin
        custom = self._custom_tools.get(name)
        return custom[0] if custom is not None else None

    def execute_tool(self, name: str, args: dict[str, Any], workspace_root: Path) -> tuple[str, bool]:
        """优先分发给插件自定义工具，否则回落到内置工具执行器；超出白名单直接拒绝。"""
        if not self.is_tool_allowed(name):
            return f"当前环境禁止调用工具：{name}", True
        custom = self._custom_tools.get(name)
        if custom is not None:
            handler = custom[1]
            try:
                return handler(args, workspace_root)
            except Exception as exc:  # noqa: BLE001
                return f"插件工具执行失败（{name}）：{exc}", True
        return execute_builtin_tool(name, args, workspace_root)

    def format_plugins_lines(self) -> list[str]:
        if not self._records:
            return ["当前未加载任何插件。"]
        lines: list[str] = []
        for rec in self._records:
            extras: list[str] = []
            if rec.tool_names:
                extras.append(f"工具={','.join(rec.tool_names)}")
            if rec.before_hooks:
                extras.append(f"before_hook={rec.before_hooks}")
            if rec.after_hooks:
                extras.append(f"after_hook={rec.after_hooks}")
            if rec.listeners:
                extras.append(f"listener={rec.listeners}")
            meta = f" [{' | '.join(extras)}]" if extras else ""
            lines.append(f"- {rec.plugin.name}{meta}：{rec.plugin.description}")
        return lines

    def __repr__(self) -> str:
        names = [rec.plugin.name for rec in self._records]
        return f"PluginManager(plugins={names!r}, custom_tools={list(self._custom_tools)!r})"


# 危险 Shell 命令匹配规则（即使开启 --auto-approve 也会由 SafetyGuardPlugin 强制拦截）。
_DANGEROUS_SHELL_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    (
        "rm -rf / 或 rm -rf ~",
        re.compile(
            r"\brm\s+"
            r"(?:-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*|-[a-zA-Z]*f[a-zA-Z]*r[a-zA-Z]*|-r\s+-f|-f\s+-r)\s+"
            r"(?:/(?:\*|\s|[;&|]|$)|~(?:/|\*|\s|[;&|]|$))"
        ),
    ),
    ("mkfs 磁盘格式化", re.compile(r"\bmkfs(?:\.[a-zA-Z0-9_-]+)?\b")),
    ("dd if= 原始块设备写入", re.compile(r"\bdd\s+[^\n]*\bif=")),
    ("Fork 炸弹", re.compile(r":\s*\(\s*\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:")),
]


def _is_sensitive_file_path(raw_path: str) -> bool:
    normalized = raw_path.strip().replace("\\", "/")
    if not normalized:
        return False
    basename = Path(normalized).name.lower()
    if basename == ".env":
        return True
    if basename.startswith(".env.") and basename != ".env.example":
        return True
    if basename == "id_rsa":
        return True
    if basename.endswith(".pem") or basename.endswith(".key"):
        return True
    return False


class SafetyGuardPlugin(AgentPlugin):
    """内置默认安全护栏插件：拦截高危 Shell 命令与敏感密钥/环境文件写入。"""

    def __init__(self) -> None:
        super().__init__(
            name="safety-guard",
            description="拦截高危 Shell 命令（rm -rf /、mkfs、dd if=、Fork 炸弹）及敏感文件写入（.env、id_rsa、*.pem、*.key）",
        )

    def _before_tool(self, ctx: ToolHookContext) -> HookDecision:
        if ctx.tool_name == "shell":
            command = str(ctx.args.get("command", ""))
            for label, pattern in _DANGEROUS_SHELL_PATTERNS:
                if pattern.search(command):
                    return HookDecision.block(f"命中高危 Shell 命令规则（{label}），禁止执行")
            return HookDecision.allow()

        if ctx.tool_name in ("write_file", "edit_file"):
            raw_path = str(ctx.args.get("path", ""))
            if _is_sensitive_file_path(raw_path):
                return HookDecision.block(f"禁止通过 {ctx.tool_name} 修改敏感文件：{raw_path}")
        return HookDecision.allow()

    def register(self, ctx: PluginContext) -> None:
        ctx.add_before_tool_hook(self._before_tool)


# 常见凭据/API Key 正则（先匹配更长的 sk-ant- 前缀，再匹配通用 sk- 前缀）。
_SECRET_PATTERNS: list[re.Pattern[str]] = [
    re.compile(r"\bsk-ant-[A-Za-z0-9_-]{4,}\b"),
    re.compile(r"\bsk-[A-Za-z0-9_-]{4,}\b"),
    re.compile(r"\bghp_[A-Za-z0-9_]{4,}\b"),
    re.compile(r"\bgho_[A-Za-z0-9_]{4,}\b"),
    re.compile(r"\bAKIA[0-9A-Z]{8,}\b"),
]


def redact_secrets(text: str) -> str:
    """将文本中匹配到的敏感 Token 替换为 [REDACTED]。"""
    redacted = text
    for pattern in _SECRET_PATTERNS:
        redacted = pattern.sub("[REDACTED]", redacted)
    return redacted


class SecretRedactorPlugin(AgentPlugin):
    """内置默认敏感信息脱敏插件：在工具结果返回给模型前将常见密钥替换为 [REDACTED]。"""

    def __init__(self) -> None:
        super().__init__(
            name="secret-redactor",
            description="在工具输出返回模型前自动脱敏 sk-ant-... / sk-... / ghp_... / gho_... / AKIA... 凭据",
        )

    def _after_tool(self, ctx: ToolAfterContext) -> str | None:
        redacted = redact_secrets(ctx.output)
        if redacted != ctx.output:
            return redacted
        return None

    def register(self, ctx: PluginContext) -> None:
        ctx.add_after_tool_hook(self._after_tool)


class ConsoleTracerPlugin(AgentPlugin):
    """内置可选追踪插件（--trace-events 开启）：订阅 EventBus 并将简洁事件行打印到 stderr。"""

    def __init__(self, stream: Any = None) -> None:
        super().__init__(
            name="console-tracer",
            description="订阅 EventBus 并将生命周期事件实时输出到 stderr",
        )
        self._stream = stream

    def _on_event(self, event: AgentEvent) -> None:
        target = self._stream if self._stream is not None else sys.stderr
        print(f"[event] {format_event_line(event)}", file=target, flush=True)

    def register(self, ctx: PluginContext) -> None:
        ctx.on_event(self._on_event)


def register_default_plugins(manager: PluginManager) -> None:
    """注册默认内置插件（除非显式传入 --no-default-plugins）。"""
    manager.register(SafetyGuardPlugin())
    manager.register(SecretRedactorPlugin())
