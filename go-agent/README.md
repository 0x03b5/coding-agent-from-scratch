# Go Coding Agent（`stage-5-events-hooks` 第五阶段：事件总线、插件机制与 Hook）

> **当前分支：`stage-5-events-hooks`（第五阶段：生命周期事件总线、插件机制与 Pre/Post Hook 管道）**
>
> **与上一阶段（`stage-4-session-context`）的区别与强化点**：
> - **强类型生命周期事件总线（`events.go`）**：新增 `AgentEvent`（`turn_start`、`llm_request`、`llm_response`、`tool_before`、`tool_after`、`compaction`、`turn_end`）与同步 `EventBus`，内置最近 `50` 条事件的环形缓存（`RecentEvents`）与订阅者 `recover()` 异常隔离——任意订阅者发生 panic 均会被安全捕获，绝不拖垮主 `Agent.Send` 流程。
> - **Pre/Post Hook 管道与外部声明式 Shell Hooks（`hooks.go` & `agent.go`）**：新增 `HookRegistry`、`BeforeToolHook`（支持改写 `Args` 或直接拦截）与 `AfterToolHook`（支持输出脱敏与转换）。工具执行遵循严格顺序：`tool_before` → `beforeTool` Hooks（若拦截则**跳过审批与执行**，记录 `blocked_by_hook` 审计并优雅回传模型）→ 权限审批与工具执行 → `afterTool` Hooks → `tool_after`。同时支持自动加载 `<workspaceRoot>/.agent/hooks.json` 或通过 `--hooks <file>` 指定外部 Shell Hook 规则（通过 stdin 传入 JSON，支持 exit 2 拦截、exit 0 JSON 决策/输出改写，超时或其他异常 fail-open）。
> - **可扩展插件机制与默认安全插件（`plugins.go` & `client.go`）**：新增 `Plugin` 接口、`PluginContext` 与 `PluginManager`，插件可一次性注册自定义工具（`CustomTool`，动态下发至 OpenAI Chat / Responses / Anthropic 三种官方 SDK 协议并接入统一审批与 Hook 流程）、前置/后置 Hook 与事件监听。默认启用两款内置插件（可用 `--no-default-plugins` 关闭）：
>   1. `safety-guard`（`SafetyGuardPlugin`）：即使在 `--auto-approve` 下也强制拦截 `rm -rf /`、`rm -rf ~`、`mkfs`、`dd if=`、fork 炸弹等高危 Shell 命令，以及对 `.env` / `.env.*`（放行 `.env.example`）、`id_rsa`、`*.pem`、`*.key` 的写入/编辑；
>   2. `secret-redactor`（`SecretRedactorPlugin`）：通过 `afterTool` Hook 在工具输出返回模型前自动将 `sk-ant-...`、`sk-...`、`ghp_...`、`gho_...`、`AKIA...` 脱敏为 `[REDACTED]`；
>   3. 可选 `console-tracer`（`ConsoleTracerPlugin`）：配合 `--trace-events` 实时将 `[event]` 轨迹输出至标准错误。
> - **增强 CLI、REPL 与离线演示（`main.go`）**：新增 `--hooks <file>`、`--trace-events`、`--no-default-plugins` 参数与 REPL 命令 `/plugins`、`/events`；升级零密钥离线演示，完整串联密钥自动脱敏、`safety-guard` 提前拦截 `rm -rf /`、Session 持久化/恢复、上下文压缩、插件清单与事件时间线。
>
> **完整演进路线**：
> 1. `stage-1-basic-loop`：Stage 1 · Mini Agent 起步（单轮单协议 Agent Loop 与只读工具）。
> 2. `stage-2-multi-protocol`：纯标准库手写 HTTP/SSE 多协议客户端与多轮 Agent Loop（看清每一层字节与协议细节）。
> 3. `stage-3-tools-approval`：6 个文件/Shell 工具、工作目录沙箱与 fail-closed 权限审批。
> 4. `stage-4-session-context`：官方 OpenAI & Anthropic SDK、用量与审计日志、Session 原子持久化/恢复、轮次边界安全的两级上下文压缩与 Token 预算监控。
> 5. `stage-5-events-hooks`（当前分支）：生命周期事件总线、插件机制（含自定义工具下发三协议）、Pre/Post Hook 管道、默认安全/脱敏插件与外部声明式 `.agent/hooks.json`。

以下命令均在 `go-agent/` 目录运行。

## 快速开始

```sh
# 离线演示（无需 API Key）：演示密钥脱敏 -> safety-guard 拦截 rm -rf / -> Session 持久化/恢复 -> 压缩 -> /plugins 与事件时间线
go run .

# 本机默认预设（Splash）多轮对话（默认启用 safety-guard 与 secret-redactor）
go run . --local chat
go run . --local responses
go run . --local anthropic

# 开启实时生命周期事件追踪，并显式指定外部 Shell Hook 配置
go run . --local chat --trace-events --hooks .agent/hooks.json

# 关闭默认内置插件（仅用于对照调试）
go run . --local chat --no-default-plugins

# 生产常用参数组合：沙箱目录 + 持久化会话 + 事件追踪 + JSONL 审计日志
go run . --local chat --workspace /tmp/demo-project --session sprint-1 --trace-events --audit-log /tmp/agent-audit.jsonl --interactive
```

### CLI 参数（Stage 5 新增与常用）

| 参数 | 说明 | 默认值 |
| --- | --- | --- |
| `--hooks <file>` | 显式加载外部 Shell Hook JSON 配置文件（省略时自动检测 `<workspaceRoot>/.agent/hooks.json`） | 自动探测 `.agent/hooks.json` |
| `--trace-events` | 启用 `console-tracer` 插件，将 `[event] ...` 实时输出到 `stderr` | 关闭 |
| `--no-default-plugins` | 禁用默认内置的 `safety-guard` 与 `secret-redactor` 插件 | 关闭（默认启用） |
| `--session <id>` | 指定会话 ID（如该 ID 已存在则自动加载继续；否则创建新会话） | 自动生成（如 `20261227-172000-a1b2`） |
| `--session-dir <dir>` | 指定会话 JSON 存储目录 | `<workspaceRoot>/.agent/sessions` |
| `--resume` | 恢复最近更新的会话（与 `--session <id>` 联用时强制恢复指定会话） | 关闭 |
| `--max-context-tokens <n>` | 上下文窗口 Token 预算上限（达 `75%` 时自动触发压缩） | `32000` |

### REPL 交互命令

| 命令 | 说明 |
| --- | --- |
| `/plugins` | 查看已加载插件、自定义工具以及当前 `before_tool` / `after_tool` Hook 数量 |
| `/events` | 查看事件总线环形缓存中最近记录的生命周期事件时间线（最多 50 条） |
| `/usage` | 查看当前会话 ID、请求数、Token 用量、累计耗时、上下文估算（`~X / Y (Z%)`）与压缩次数 |
| `/compact` | 手动触发上下文压缩，输出压缩前后的消息条数与估算 Token 变化 |
| `/save` | 立即将当前会话原子保存到磁盘并输出文件路径 |
| `/sessions` | 按更新时间倒序展示所有已保存会话（消息数、Token、压缩次数） |
| `/load <id>` | 切换加载另一个已保存会话（自动清空本会话工具审批缓存，确保安全） |
| `/reset` | 清空上下文历史、审批授权、用量统计与压缩计数 |
| `/exit` | 退出多轮对话 |

## 外部声明式 Shell Hooks（`.agent/hooks.json`）

在工作目录创建 `.agent/hooks.json`（或通过 `--hooks <file>` 指定路径），无需改动 Go 代码即可按工具名称或通配符 `"*"` 挂载外部命令：

```json
{
  "before_tool": [
    {
      "matcher": "shell",
      "command": "payload=$(cat); echo \"$payload\" | grep -q 'curl ' && { echo '禁止执行 curl' >&2; exit 2; }; exit 0",
      "timeout_seconds": 5
    }
  ],
  "after_tool": [
    {
      "matcher": "*",
      "command": "cat >/dev/null; printf '{\"output\":\"自定义改写后的输出\"}'",
      "timeout_seconds": 5
    }
  ]
}
```

协议约定：
- **输入（stdin）**：JSON 负载，包含 `event`（`before_tool` / `after_tool`）、`session_id`、`step`、`tool_name`、`risk`、`args`（`after_tool` 额外附带 `output` 与 `error`），并在 `workspaceRoot` 目录下执行。
- **退出码 `0`**：放行；若 `before_tool` 的 stdout 为 JSON `{"decision":"block","reason":"..."}` 则拦截；若 `after_tool` 的 stdout 为 JSON `{"output":"..."}` 则替换工具输出。
- **退出码 `2`**：`before_tool` 直接拦截，使用 `stderr`（为空时退回 `stdout`）作为拦截原因。
- **其他非零退出码或超时**：遵循 fail-open 原则，仅输出告警并放行，确保外部脚本异常不会阻塞 Agent。

## 编写自定义插件

实现 `Plugin` 接口并通过 `PluginManager.Register(...)` 注册即可同时扩展自定义工具、Hook 与事件监听：

```go
type MyPlugin struct{}

func (MyPlugin) Name() string        { return "my-plugin" }
func (MyPlugin) Description() string { return "注册自定义工具与事件订阅示例" }

func (MyPlugin) Register(ctx *PluginContext) {
	ctx.RegisterTool(CustomTool{
		Def: ToolDef{
			Name:        "ping_tool",
			Description: "返回 pong",
			Risk:        RiskReadOnly,
			Schema:      Object{"type": "object", "properties": Object{}, "additionalProperties": false},
		},
		Execute: func(workspaceRoot string, args Object) (string, bool) {
			return "pong", false
		},
	})
	ctx.OnEvent(func(ev AgentEvent) {
		// 订阅生命周期事件
	})
}
```

注册后将 `client.ExtraTools = pluginManager.ExtraToolDefs()`，自定义工具会自动随 `chat`、`responses`、`anthropic` 三种协议发送给模型。

## Splash 说明与本地模型切换

**Splash** 默认监听 `http://127.0.0.1:18354/v1`，同时兼容 OpenAI Chat Completions、OpenAI Responses 与 Anthropic Messages 三种协议。`--local` 模式默认对接 Splash（模型 `local/qwen4`，占位密钥 `"local"`，严格隔离云端 `OPENAI_API_KEY` / `ANTHROPIC_API_KEY`）。

配置优先级：**CLI 参数（`--base-url`、`--model`） > 环境变量（`LOCAL_BASE_URL`、`LOCAL_MODEL`、`LOCAL_API_KEY`） > 默认值（Splash）**。

```sh
# Ollama
go run . --local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5-coder:7b "列出当前目录文件"

# LM Studio / vLLM（或使用环境变量 LOCAL_BASE_URL / LOCAL_MODEL / LOCAL_API_KEY）
LOCAL_BASE_URL=http://127.0.0.1:1234/v1 LOCAL_MODEL=qwen2.5-coder-7b-instruct go run . --local chat
```

## 从 Java 对照阅读

`main.go` → `events.go` → `hooks.go` → `plugins.go` → `agent.go` → `session.go` → `context.go` → `tools.go` → `client.go`

- **事件总线（`events.go`）**：`EventBus` 对应 Java 中带 `CopyOnWrite` 快照和有界队列（50 条）的同步发布器；`safeInvokeSubscriber` 用 `defer + recover()` 实现类似 Java `try { listener.accept(ev); } catch (Throwable t) {}` 的故障隔离。
- **Hook 管道（`hooks.go`）**：`HookRegistry` 对应有序拦截器链（`List<BeforeToolHook>` / `List<AfterToolHook>`）；外部 Shell Hook 用 `exec.CommandContext` + 独立进程组实现类似 `ProcessBuilder` + `waitFor(timeout)` 的安全超时回收。
- **插件机制（`plugins.go`）**：`Plugin` 接口与 `PluginContext` 对应 Java 的插件 SPI + 注册上下文模式，保持零反射、零外部依赖，方便单步调试。
- **Agent Loop 与三协议（`agent.go` / `client.go`）**：完整保留 Stage 3 工具沙箱与 fail-closed 审批、Stage 4 会话原子持久化与轮次边界安全压缩，并在 `Client.effectiveTools()` 中将插件自定义工具透传至三种官方 SDK 协议。

## 其他模型服务（云端）

省略 `--local` 并提供问题或 `--interactive`。密钥仅通过环境变量读取：

| AGENT_PROTOCOL | 端点环境变量（可用 `--base-url` 覆盖） | 模型与密钥环境变量（模型可用 `--model` 覆盖） |
| --- | --- | --- |
| chat | `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| responses | `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| anthropic（默认） | `ANTHROPIC_BASE_URL`（兼容 `ANTHROPIC_MESSAGES_URL`，默认 `https://api.anthropic.com`） | `ANTHROPIC_MODEL`、`ANTHROPIC_API_KEY` |

## 测试

```sh
go test -v -count=1 ./...
SPLASH_TEST=1 go test -v -count=1 ./...
```

第一条无需真实 API Key，完整覆盖 Stage 1~5 所有单元测试（事件总线顺序/退订/环形缓存/panic 隔离、自定义插件工具三协议下发与执行、`SafetyGuardPlugin`、`SecretRedactorPlugin`、外部 `.agent/hooks.json`、Session 持久化与两级压缩、官方 SDK 端到端与 6 个工具沙箱边界）。第二条额外运行对接本机服务的三协议集成测试。
