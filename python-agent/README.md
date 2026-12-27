# Python 3.10+ Coding Agent

> **当前分支：`stage-5-events-hooks`（第五阶段：事件总线、插件机制与 Hook 管道）**
>
> 在 Stage 4（官方 OpenAI / Anthropic SDK、6 个受控工具、沙箱审批、审计、会话持久化与上下文压缩）的基础上，新增零额外依赖的强类型生命周期事件总线（`events.py`）、前置/后置 Hook 管道与外部声明式 Shell Hook（`hooks.py`），以及可扩展的插件机制与内置安全/脱敏/追踪插件（`plugins.py`）。

## 分支渐进学习路线

1. **`stage-1-basic-loop`**：Stage 1 · Mini Agent 起步（单轮单协议工具调用）。
2. **`stage-2-multi-protocol`**：零依赖手写 `urllib` + SSE 生成器，看清 OpenAI Chat / Responses / Anthropic Messages 三种协议的底层报文。
3. **`stage-3-tools-approval`**：在零依赖基础上引入 6 个文件/Shell 工具、工作目录沙箱与人工权限审批。
4. **`stage-4-session-context`**：切换官方 `openai` / `anthropic` SDK，补齐超时重试、用量与 JSONL 审计、本地会话持久化、跨实例恢复与按轮次边界的上下文压缩。
5. **`stage-5-events-hooks`（当前分支）**：新增 `EventBus`、`HookRegistry` + 外部 `.agent/hooks.json` Shell Hook、`PluginManager` 与内置默认插件（`safety-guard`、`secret-redactor`）及可选事件追踪插件（`console-tracer`），并支持插件动态注册自定义工具同步下发至三种协议。

## 与上一阶段（`stage-4-session-context`）的区别与强化点

| 维度 | 上一阶段（`stage-4-session-context`） | `stage-5-events-hooks`（当前分支） |
| --- | --- | --- |
| 生命周期可观测性 | 仅记录工具级 `AuditEvent` 与会话 `Usage` | 新增 `events.py`（`AgentEvent` + `EventBus`），覆盖 `turn_start` / `llm_request` / `llm_response` / `tool_before` / `tool_after` / `compaction` / `turn_end` 七类事件，带 50 条环形缓冲与订阅者异常隔离 |
| Pre / Post Hook 管道 | 工具直接进入审批与执行，无前置拦截与后置改写点 | 新增 `hooks.py`（`ToolHookContext` / `ToolAfterContext` / `HookDecision` / `HookRegistry`）：`before_tool` 支持串联改写参数或拦截（跳过审批与执行，审计记录 `blocked_by_hook`）；`after_tool` 支持输出脱敏与变换 |
| 外部声明式 Shell Hook | 不支持 | 自动加载 `<workspace>/.agent/hooks.json` 或显式 `--hooks <file>`；通过 stdin 传入 JSON，按退出码（`0` 放行/解析 JSON、`2` 拦截、其他错误或超时 fail-open）控制工具执行 |
| 插件机制与自定义工具 | 工具列表固定为内置 6 个工具 | 新增 `plugins.py`（`AgentPlugin` / `PluginContext` / `PluginManager`），插件可动态注册自定义 `ToolSpec` + Handler、事件监听与 Hook；`Client` 自动将自定义工具同步下发到 Chat / Responses / Anthropic 三协议 |
| 内置默认安全与脱敏 | 依赖人工审批，开启 `--auto-approve` 后缺少硬护栏，且读取含密钥文件会原样发给模型 | 默认启用 `SafetyGuardPlugin`（拦截 `rm -rf /`、`rm -rf ~`、`mkfs`、`dd if=`、Fork 炸弹及 `.env`/`id_rsa`/`*.pem`/`*.key` 写入，即使 `--auto-approve` 也生效）与 `SecretRedactorPlugin`（返回模型前将常见密钥脱敏为 `[REDACTED]`），可选 `--trace-events` 开启 `ConsoleTracerPlugin` |
| CLI 与 REPL | 支持会话与压缩相关参数及命令 | 新增 `--hooks`、`--trace-events`、`--no-default-plugins` 参数与 `/plugins`、`/events` 命令；完整保留 Stage 3 / SDK / Stage 4 全部能力，零新增第三方依赖 |

## 安装依赖与快速开始

以下命令都在 `python-agent/` 目录运行：

```sh
# 1. 创建虚拟环境并安装官方 SDK（无任何新增依赖）
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt

# 2. Stage 5 离线演示（零 API Key：密钥脱敏 + 高危命令 Hook 拦截 -> 会话持久化/恢复 -> 压缩 -> 插件与事件时间线）
.venv/bin/python main.py

# 3. 本机 Splash 多轮对话（默认启用 safety-guard 与 secret-redactor，开启 --trace-events 实时追踪事件）
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --trace-events
.venv/bin/python main.py --local responses --workspace /tmp/demo-ws --hooks /tmp/demo-ws/.agent/hooks.json
.venv/bin/python main.py --local anthropic --workspace /tmp/demo-ws --audit-log /tmp/demo-audit.jsonl

# 4. 如需禁用默认内置插件（仅用于调试对照）
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --no-default-plugins
```

### Stage 5 新增 CLI 参数

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `--hooks <file>` | 自动检测 `<workspace>/.agent/hooks.json` | 指定外部声明式 Shell Hook JSON 配置文件 |
| `--trace-events` | 关闭 | 启用 `ConsoleTracerPlugin`（`console-tracer`），将生命周期事件实时以 `[event] ...` 打印到 `stderr` |
| `--no-default-plugins` | 关闭 | 禁用默认内置插件（`safety-guard` 与 `secret-redactor`） |

（完整保留 Stage 4 的 `--session`、`--session-dir`、`--resume`、`--max-context-tokens`、`--audit-log`、`--timeout`、`--max-retries`、`--base-url`、`--model`、`--auto-approve` 等全部参数。）

### 交互模式（REPL）命令

- `/plugins`：查看当前已加载的插件列表、各插件注册的工具/Hook/监听器数量，以及 Hook 管道与外部配置文件状态。
- `/events [n]`：查看 `EventBus` 环形缓冲中最近 `n` 条（默认 20 条，最多保留 50 条）生命周期事件时间线。
- `/usage`：查看当前 `session_id`、累计请求与 Token/延迟统计、上下文估算占用（`~X / Y (Z%)`）以及压缩次数。
- `/sessions`、`/save`、`/load <id>`、`/compact`、`/reset`、`/exit`：与 Stage 4 完全一致。

## 外部声明式 Shell Hook（`.agent/hooks.json`）

在工作目录放置 `.agent/hooks.json`（或通过 `--hooks <file>` 显式指定）即可用任意脚本语言扩展前置拦截或后置脱敏/改写：

```json
{
  "before_tool": [
    {
      "matcher": "shell",
      "command": "python3 -c \"import json,sys; d=json.load(sys.stdin); sys.exit(2) if 'curl' in d['args'].get('command','') else sys.exit(0)\"",
      "timeout_seconds": 5
    }
  ],
  "after_tool": [
    {
      "matcher": "*",
      "command": "python3 -c \"import json,sys; d=json.load(sys.stdin); print(json.dumps({'output': d['output'].replace('INTERNAL_HOST', '[HOST]')}))\"",
      "timeout_seconds": 5
    }
  ]
}
```

协议约定：
- `matcher` 支持精确工具名（如 `"shell"`）或通配符 `"*"`。
- Agent 在 `workspace_root` 下执行命令，通过 `stdin` 传入 JSON（包含 `event`、`session_id`、`step`、`tool_name`、`risk`、`args`，`after_tool` 额外包含 `output` 与 `error`）。
- 退出码 `0`：放行；若 `before_tool` 的 `stdout` 为 `{"decision":"block","reason":"..."}` 则拦截；若 `after_tool` 的 `stdout` 为 `{"output":"..."}` 则替换工具输出。
- 退出码 `2`：`before_tool` 立即拦截，优先使用 `stderr`（否则 `stdout`）作为拦截原因。
- 其他非零退出码或超时：遵循 **fail-open** 放行，避免外部脚本故障卡死主 Agent。

## 编写自定义插件示例

```python
from pathlib import Path
from typing import Any

from agent import Agent
from client import Client
from plugins import AgentPlugin, PluginContext, PluginManager, register_default_plugins
from tools import RISK_READ_ONLY, ToolSpec


class EchoUpperPlugin(AgentPlugin):
    def __init__(self) -> None:
        super().__init__(name="echo-upper", description="示例插件：新增 echo_upper 自定义工具")

    def register(self, ctx: PluginContext) -> None:
        spec = ToolSpec(
            name="echo_upper",
            description="将输入文本转换为大写返回。",
            schema={
                "type": "object",
                "required": ["text"],
                "properties": {"text": {"type": "string"}},
                "additionalProperties": False,
            },
            risk=RISK_READ_ONLY,
        )

        def handler(args: dict[str, Any], _workspace_root: Path) -> tuple[str, bool]:
            return str(args.get("text", "")).upper(), False

        ctx.register_tool(spec, handler)
        ctx.on_event(lambda ev: print(f"[custom] {ev.event_type} step={ev.step}"))


manager = PluginManager()
register_default_plugins(manager)
manager.register(EchoUpperPlugin())

client = Client.configure("chat", local=True, tool_provider=manager.all_tool_specs)
agent = Agent("chat", client.complete, plugin_manager=manager)
```

## Splash 与本地模型配置

`--local [chat|responses|anthropic]` 的配置优先级与安全约定与 Stage 4 完全一致：

> **命令行参数（`--base-url`、`--model`） > 环境变量（`LOCAL_BASE_URL`、`LOCAL_MODEL`、`LOCAL_API_KEY`） > 默认预设（`http://127.0.0.1:18354/v1`、`local/qwen4`、`"local"`）**

- `--local` 模式严格隔离云端密钥，不读取 `OPENAI_API_KEY` / `ANTHROPIC_API_KEY`。
- 自动规范化 Anthropic URL（剥离尾部 `/v1/messages` 或 `/v1`）并为 `127.0.0.1` / `localhost` / `::1` 绕过系统代理。

## 工具执行顺序与安全边界

单次工具调用在 `Agent._run_call()` 中严格按以下 5 步执行：

1. 发布 `tool_before` 事件到 `EventBus`。
2. 串联执行 `before_tool` Hook（可改写 `args`）；任一 Hook 返回 `blocked=True` 时**立即短路**，不调用 `approver`、不执行工具，写入 `decision="blocked_by_hook"` 的 `AuditEvent`，发布 `tool_after`（`error=True`），并把拦截原因返回给模型优雅续跑。
3. 执行权限审批（`read_only` 自动放行，`write`/`exec` 默认人工审批）与工具执行（支持内置 6 工具与插件自定义工具）。
4. 串联执行 `after_tool` Hook（如 `SecretRedactorPlugin` 脱敏、外部 Shell Hook 改写输出）。
5. 写入 `AuditEvent` 并发布 `tool_after` 事件。

## 从 Java 对照阅读

`main.py` → `agent.py` → `events.py` → `hooks.py` → `plugins.py` → `session.py` → `tools.py` → `client.py`

- **`events.py`**：对应 Java 的 `ApplicationEventPublisher` + 环形队列事件历史；所有 DTO 均显式编写 `__init__` / `__repr__` / `__eq__` / `to_dict()`（不使用 `@dataclass` 魔法），并在 `publish()` 中用 `try/except` 隔离订阅者异常。
- **`hooks.py`**：对应 Java 的 `FilterChain`（`before_tool` / `after_tool`）与外部进程策略执行器（`ProcessBuilder` + `stdin`/`stdout`/`exitCode`）。
- **`plugins.py`**：对应 Java 的插件 SPI（`AgentPlugin`、`PluginContext`、`PluginManager`），由 `PluginManager.all_tool_specs()` 动态汇总内置工具与插件工具，并交给 `Client` 统一适配三种协议。

## 测试

```sh
# 零密钥单元测试（Stage 3 工具/沙箱/审批 + 官方 SDK 回环端到端 + Stage 4 会话/压缩 + Stage 5 事件/插件/Hook）
.venv/bin/python -m unittest -v

# 运行 Stage 5 离线演示
.venv/bin/python main.py

# 联调本机 Splash（或通过 LOCAL_BASE_URL / LOCAL_MODEL 指定的兼容本地服务）
SPLASH_TEST=1 .venv/bin/python -m unittest -v
```

测试套件包含 `test_agent.py`、`test_session.py` 与 `test_plugins_hooks.py`。
