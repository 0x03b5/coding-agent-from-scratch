# Go Coding Agent（`stage-6-mcp-subagent` 第六阶段：MCP、SubAgent 与任务调度）

> **当前分支：`stage-6-mcp-subagent`（第六阶段：MCP `stdio` JSON-RPC 2.0 客户端、隔离 SubAgent 委派与有界并发任务调度）**
>
> **与上一阶段（`stage-5-events-hooks`）的区别与强化点**：
> - **零外部依赖 MCP `stdio` JSON-RPC 2.0 客户端（`mcp.go`）**：新增 `McpServerConfig`、`McpClient` 与 `McpManager`。支持自动探测 `<workspaceRoot>/.agent/mcp.json` 或通过 `--mcp-config <file>` 显式加载配置，拉起本地 MCP 子进程完成标准 `initialize`（`2024-11-05`）→ `notifications/initialized` → `tools/list` → `tools/call` 闭环，按整数 `id` 精确关联响应、干净忽略 stderr 与通知消息、支持单次调用超时与进程组优雅回收。所有发现的远端工具自动以 `mcp__<serverName>__<toolName>` 注册为 `PluginManager` 自定义工具（`readOnlyHint=true` → `RiskReadOnly`，否则 `RiskExec`），天然复用 `before_tool` / `after_tool` Hooks、`Approver`、`SecretRedactorPlugin`、`EventBus`、`AuditLogger` 与三种官方 SDK 协议。
> - **隔离 SubAgent 委派与递归深度防护（`subagent.go` & `agent.go` & `client.go`）**：新增 `SubAgentRunner`、`SubAgentTask`、`SubAgentResult`、`TaskRecord` 及 `SubAgentPlugin`（`subagent-orchestrator`）。子智能体拥有独立空白历史（不污染父历史也不覆盖父会话文件）、角色专用系统提示词（`research` / `reviewer` / `implementer`）与有界步数上限（默认 `6`、上限 `8`）；默认仅开放 3 个只读工具（`runtime_version`、`list_files`、`read_file`），开启 `allow_write=true` 时开放全部 6 个工作区工具并复用父 `Approver`（fail-closed）；严格执行**递归深度防护**——子 Agent 绝不注入 `delegate_task` 或 `run_parallel_tasks`。共享 `EventBus` 与 `HookRegistry`，新增 `subagent_start` / `subagent_end` 生命周期事件，并将子 Agent 的 Token 用量以并发安全的方式汇总回父 `Agent.Usage()`。
> - **有界并发任务调度器（`subagent.go`）**：新增 `TaskScheduler`（默认并发 `3`、上限 `5`，支持 `--max-concurrency <n>`），基于 `sync.WaitGroup` + 有界信号量通道（`make(chan struct{}, limit)`）调度 `run_parallel_tasks`，保证输出严格保持输入顺序、单个子任务失败/panic 绝不影响兄弟任务，并记录最近执行历史供 `/tasks` 查看。
> - **增强 CLI、REPL、内置 Demo MCP 服务端与离线演示（`main.go`）**：新增 `--mcp-config <file>`、`--max-concurrency <n>` 与 REPL 命令 `/mcp`、`/tasks`；内置极简纯 Go `--mcp-demo-server`（提供只读 `word_count` 工具），升级零密钥离线演示，真实跑通跨进程 MCP stdio 握手/调用、密钥脱敏、并发调度 2 个只读 SubAgent、Token 汇总与全量事件时间线。
>
> **完整演进路线**：
> 1. `stage-1-basic-loop`：Stage 1 · Mini Agent 起步（单轮单协议 Agent Loop 与只读工具）。
> 2. `stage-2-multi-protocol`：纯标准库手写 HTTP/SSE 多协议客户端与多轮 Agent Loop（看清每一层字节与协议细节）。
> 3. `stage-3-tools-approval`：6 个文件/Shell 工具、工作目录沙箱与 fail-closed 权限审批。
> 4. `stage-4-session-context`：官方 OpenAI & Anthropic SDK、用量与审计日志、Session 原子持久化/恢复、轮次边界安全的两级上下文压缩与 Token 预算监控。
> 5. `stage-5-events-hooks`：生命周期事件总线、插件机制（含自定义工具下发三协议）、Pre/Post Hook 管道、默认安全/脱敏插件与外部声明式 `.agent/hooks.json`。
> 6. `stage-6-mcp-subagent`（当前分支）：MCP `stdio` JSON-RPC 2.0 客户端、隔离 SubAgent 委派、有界并发 `TaskScheduler` 与 `/mcp`、`/tasks` 观测命令。

以下命令均在 `go-agent/` 目录运行。

## 快速开始

```sh
# 离线演示（无需 API Key）：真实拉起内置 MCP stdio 服务端 -> 调用 mcp__demo__word_count -> 密钥脱敏 -> 并发调度 2 个只读 SubAgent -> /mcp /tasks /plugins /usage /events
go run .

# 本机默认预设（Splash）多轮对话（自动探测 .agent/mcp.json，内置 subagent-orchestrator）
go run . --local chat
go run . --local responses
go run . --local anthropic

# 显式指定 MCP 配置与 SubAgent 并发上限，并开启事件追踪
go run . --local chat --mcp-config .agent/mcp.json --max-concurrency 4 --trace-events

# 生产常用参数组合：沙箱目录 + MCP 配置 + 持久化会话 + 事件追踪 + JSONL 审计日志
go run . --local chat --workspace /tmp/demo-project --mcp-config /tmp/mcp.json --session sprint-1 --trace-events --audit-log /tmp/agent-audit.jsonl --interactive
```

### CLI 参数（Stage 6 新增与常用）

| 参数 | 说明 | 默认值 |
| --- | --- | --- |
| `--mcp-config <file>` | 显式加载 MCP JSON 配置文件（省略时自动探测 `<workspaceRoot>/.agent/mcp.json`） | 自动探测 `.agent/mcp.json` |
| `--max-concurrency <n>` | `TaskScheduler` 默认最大并发 SubAgent 数量（范围 `1~5`） | `3` |
| `--hooks <file>` | 显式加载外部 Shell Hook JSON 配置文件（省略时自动探测 `<workspaceRoot>/.agent/hooks.json`） | 自动探测 `.agent/hooks.json` |
| `--trace-events` | 启用 `console-tracer` 插件，将 `[event] ...` 实时输出到 `stderr` | 关闭 |
| `--no-default-plugins` | 禁用默认内置的 `safety-guard` 与 `secret-redactor` 插件 | 关闭（默认启用） |
| `--session <id>` | 指定会话 ID（如该 ID 已存在则自动加载继续；否则创建新会话） | 自动生成 |
| `--session-dir <dir>` | 指定会话 JSON 存储目录 | `<workspaceRoot>/.agent/sessions` |
| `--resume` | 恢复最近更新的会话（与 `--session <id>` 联用时强制恢复指定会话） | 关闭 |
| `--max-context-tokens <n>` | 上下文窗口 Token 预算上限（达 `75%` 时自动触发压缩） | `32000` |

### REPL 交互命令

| 命令 | 说明 |
| --- | --- |
| `/mcp` | 查看已连接的 MCP Server 状态与动态发现的 `mcp__<server>__<tool>` 工具及风险等级 |
| `/tasks` | 查看最近执行的 SubAgent / 并行调度任务历史（ID、角色、权限、状态、Token、耗时） |
| `/plugins` | 查看已加载插件、自定义工具以及当前 `before_tool` / `after_tool` Hook 数量 |
| `/events` | 查看事件总线环形缓存中最近记录的生命周期事件时间线（含 `subagent_start` / `subagent_end`） |
| `/usage` | 查看当前会话 ID、请求数、Token 用量（含汇总的 SubAgent 用量）、累计耗时与上下文预算 |
| `/compact` | 手动触发上下文压缩，输出压缩前后的消息条数与估算 Token 变化 |
| `/save` | 立即将当前会话原子保存到磁盘并输出文件路径 |
| `/sessions` | 按更新时间倒序展示所有已保存会话 |
| `/load <id>` | 切换加载另一个已保存会话（自动清空本会话工具审批缓存） |
| `/reset` | 清空上下文历史、审批授权、用量统计与压缩计数 |
| `/exit` | 退出多轮对话（并优雅关闭所有已连接的 MCP 子进程） |

## MCP 配置（`.agent/mcp.json`）

在工作目录创建 `.agent/mcp.json`（或通过 `--mcp-config <file>` 指定路径），遵循业界通用的 `mcpServers` JSON 结构：

```json
{
  "mcpServers": {
    "demo": {
      "command": "go",
      "args": ["run", ".", "--mcp-demo-server"],
      "env": {
        "DEMO_MODE": "1"
      },
      "timeout_seconds": 15
    }
  }
}
```

工作机制：
1. 启动时 `McpManager` 通过 `stdio` 启动每个配置的 MCP 子进程，发送 `initialize`（`2024-11-05`）与 `notifications/initialized` 完成握手；
2. 调用 `tools/list` 发现远端工具并按 **`mcp__<serverName>__<toolName>`** 命名注册进 `PluginManager`；
3. 风险映射：`annotations.readOnlyHint == true` 映射为 `RiskReadOnly`（自动放行，但仍经过 Hook/脱敏/审计/事件总线）；其余统一映射为 `RiskExec`（必须通过 `Approver` 审批）；
4. 退出时自动通过 `McpManager.Close()` 关闭 stdin 并在宽限期后回收进程组，避免残留僵尸进程。

## SubAgent 委派与并发调度架构

主 Agent 通过内置 `subagent-orchestrator` 插件获得两个编排工具：
- **`delegate_task`**：委派单个子任务给隔离的 SubAgent（可选 `role`: `research` / `reviewer` / `implementer`，`allow_write`: 默认 `false`，`max_steps`: 默认 `6` / 上限 `8`）。
- **`run_parallel_tasks`**：按有界并发度（默认 `3`、上限 `5`）批量扇出多个子任务，按输入顺序汇总 JSON 结果。

核心安全与隔离约束：
- **上下文隔离**：每个子 Agent 拥有独立空 `history`，不污染父 Agent 对话历史，也不写入父 `SessionStore`。
- **最小权限默认只读**：`allow_write=false` 时子 Agent 仅允许 `runtime_version`、`list_files`、`read_file`；`allow_write=true` 时才开放 6 个工作区工具，并复用父 `Approver`（未配置则 fail-closed 拒绝）。
- **递归深度防护**：子 Agent 绝不注入 `delegate_task` / `run_parallel_tasks`，从工具下发与运行时 `AllowedTools` 两层双重阻断无限嵌套委派。
- **并发与故障隔离**：`TaskScheduler` 使用 `sync.WaitGroup` + `sem := make(chan struct{}, limit)` 严格限制同时运行峰值；单任务失败或 panic 不会取消兄弟任务；父 `Agent.Usage()`、`EventBus`、`HookRegistry`、`AuditLogger` 均已实现并发安全保护。

## 外部声明式 Shell Hooks（`.agent/hooks.json`）

完整保留 Stage 5 外部 Shell Hook 机制：工作目录存在 `.agent/hooks.json`（或通过 `--hooks <file>` 指定）时自动加载，同时对内置工具、MCP 工具与 SubAgent 内部工具调用统一生效。

## Splash 说明与本地模型切换

**Splash** 默认监听 `http://127.0.0.1:18354/v1`，同时兼容 OpenAI Chat Completions、OpenAI Responses 与 Anthropic Messages 三种协议。`--local` 模式默认对接 Splash（模型 `local/qwen4`，占位密钥 `"local"`，严格隔离云端 `OPENAI_API_KEY` / `ANTHROPIC_API_KEY`）。

配置优先级：**CLI 参数（`--base-url`、`--model`） > 环境变量（`LOCAL_BASE_URL`、`LOCAL_MODEL`、`LOCAL_API_KEY`） > 默认值（Splash）**。

```sh
# Ollama
go run . --local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5-coder:7b "列出当前目录文件"

# LM Studio / vLLM
LOCAL_BASE_URL=http://127.0.0.1:1234/v1 LOCAL_MODEL=qwen2.5-coder-7b-instruct go run . --local chat
```

## 从 Java 对照阅读

`main.go` → `mcp.go` → `subagent.go` → `events.go` → `hooks.go` → `plugins.go` → `agent.go` → `session.go` → `context.go` → `tools.go` → `client.go`

- **MCP `stdio` 客户端（`mcp.go`）**：`McpClient` 对应 Java 中的 `ProcessBuilder` + 后台读取线程 + `ConcurrentHashMap<Long, CompletableFuture<JsonNode>>` 响应关联模型；Go 里用 `sync.Mutex` + `map[int64]chan jsonRPCResponse` + `select` 超时清晰表达。
- **SubAgent 与并发调度（`subagent.go`）**：`SubAgentRunner` 为每次委派构造干净的 `Agent` 实例；`TaskScheduler.RunParallel` 用 `sync.WaitGroup` + 缓冲 channel `sem := make(chan struct{}, limit)` 实现等价于 Java `ExecutorService` + `Semaphore` 的有界并发控制。
- **并发安全观测与汇总（`agent.go` / `events.go` / `hooks.go` / `plugins.go`）**：使用 `sync.Mutex` / `sync.RWMutex` 保护父 Agent `SessionUsage`、事件总线缓存、Hook 注册表与插件工具索引，在 `go test -race` 下零数据竞争。

## 测试

```sh
gofmt -l .
go vet ./...
go test -race -v -count=1 ./...
SPLASH_TEST=1 go test -v -count=1 ./...
```

前三条无需真实 API Key，开启 Go 竞态检测器（`-race`）完整覆盖 Stage 1~6 全部单元测试（真实跨进程 MCP `stdio` 握手/发现/调用/脱敏/审批/超时/三协议下发/关闭、SubAgent 隔离/只读边界/递归防护/Token 汇总/事件发布、`TaskScheduler` 有界并发峰值/顺序保持/失败隔离、Stage 5 事件与 Hook、Stage 4 会话与压缩、Stage 3 工具沙箱与审批）。
