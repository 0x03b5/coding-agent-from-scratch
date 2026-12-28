# Go Coding Agent（`stage-7-acp-server` 第七阶段：标准 ACP v1 Server，接入外部 Coding Agent 客户端）

> **当前分支：`stage-7-acp-server`（第七阶段：标准 ACP v1 `stdio` JSON-RPC 2.0 Server、双向权限审批、会话管理与历史重放、实时取消与全阶段能力整合）**
>
> **与上一阶段（`stage-6-mcp-subagent`）的区别与强化点**：
> - **可取消的 `Agent` 执行循环（`agent.go` & `client.go`）**：新增 `ErrTurnCancelled`、`ErrMaxStepsReached`、`Agent.SendWithContext(ctx, question, emit)` 与 `Client.CompleteWithContext(ctx, history, emit)`（原有 `Send` / `Complete` 通过 `context.Background()` 保持 100% 兼容）。在每个模型步前、模型返回后、工具审批与工具执行前后均检查 `ctx.Err()`，收到取消信号立即中止并丢弃未提交的 `pending` 历史，绝不污染内存或磁盘上的 `SessionStore` 快照。同时在 `ApprovalRequest` 透传 `CallID`、在 `tool_before` / `tool_after` 事件中透传 `args` 与 `output_preview`，为 ACP 工具流事件提供完整载荷。
> - **零新增依赖的标准 ACP v1 `stdio` JSON-RPC 2.0 服务端（`acp.go`）**：新增 `AcpServer`（面向 `io.Reader` / `io.Writer`，实机 `--acp` 复用 `os.Stdin`/`os.Stdout`，测试与离线演示复用 `io.Pipe()`）。采用单读循环（16MB `bufio.Scanner` 缓冲）+ `writeMu` 串行化单行 JSON 写入 + `sync.WaitGroup` 管理的独立 `session/prompt` goroutine，使主读循环永不阻塞，能够并发接收客户端的 `session/request_permission` 回复与 `session/cancel` 取消通知；全部诊断日志严格输出至 `os.Stderr`。
> - **完整 ACP v1 协议与双向权限审批（`acp.go` & `session.go`）**：完整支持 `initialize`（`protocolVersion: 1`、`agentCapabilities`）、`session/new`（支持 `cwd` 校验与动态 `mcpServers`）、`session/list`（融合 `SessionStore` 与活跃会话并扩展 `cwd`/`title`）、`session/load`（恢复持久化会话并重放 `user_message_chunk` / `agent_message_chunk` 历史）、`session/prompt`（支持 `text` / `resource` 嵌入上下文及纯字符串防御兼容，实时推送 `agent_message_chunk`、`tool_call`、`tool_call_update`）、`session/cancel`（通知/请求双模式立即中断在途权限等待或模型流）与 `session/close`（回收会话级 `McpManager`）。非只读工具通过 `Approver` 桥接为 Agent → Client 双向 `session/request_permission` 请求，严格遵循 **fail-closed** 原则（仅 `outcome="selected"` 且 `optionId` 为 `allow_once` / `allow_always` 时放行，其余一律拒绝）。
> - **CLI `--acp` 模式与 Stage 7 离线回环演示（`main.go`）**：新增 `--acp` 启动参数（完整继承 `--local`、`--base-url`、`--model`、`--workspace`、`--session-dir`、`--hooks`、`--mcp-config`、`--max-concurrency`、`--trace-events`、`--auto-approve`、`--audit-log` 等全部能力），并在无参 `go run .` 离线演示中保留 Stage 6 演示闭环的同时新增基于 `io.Pipe()` 的 Stage 7 ACP 全链路回环演示。
>
> **完整演进路线**：
> 1. `stage-1-basic-loop`：Stage 1 · Mini Agent 起步（单轮单协议 Agent Loop 与只读工具）。
> 2. `stage-2-multi-protocol`：纯标准库手写 HTTP/SSE 多协议客户端与多轮 Agent Loop（看清每一层字节与协议细节）。
> 3. `stage-3-tools-approval`：6 个文件/Shell 工具、工作目录沙箱与 fail-closed 权限审批。
> 4. `stage-4-session-context`：官方 OpenAI & Anthropic SDK、用量与审计日志、Session 原子持久化/恢复、轮次边界安全的两级上下文压缩与 Token 预算监控。
> 5. `stage-5-events-hooks`：生命周期事件总线、插件机制（含自定义工具下发三协议）、Pre/Post Hook 管道、默认安全/脱敏插件与外部声明式 `.agent/hooks.json`。
> 6. `stage-6-mcp-subagent`：MCP `stdio` JSON-RPC 2.0 客户端、隔离 SubAgent 委派、有界并发 `TaskScheduler` 与 `/mcp`、`/tasks` 观测命令。
> 7. `stage-7-acp-server`（当前分支）：标准 ACP v1 `stdio` JSON-RPC 2.0 Server、双向权限审批、会话重放与即时取消，直接对接 T3 Code / Zed 等外部 Coding Agent 客户端。

以下命令均在 `go-agent/` 目录运行。

## 快速开始

```sh
# 离线演示（无需 API Key）：依次运行 Stage 6（MCP + 脱敏 + SubAgent 并发调度）与 Stage 7（ACP v1 io.Pipe() 回环演示）
go run .

# 作为标准 ACP v1 Server 启动（对接本机 Splash 默认模型，stdout 仅输出 JSON-RPC 2.0 帧，诊断日志走 stderr）
go run . --acp --local chat

# 编译独立二进制供外部 ACP 客户端（T3 Code / Zed 等）直接拉起
go build -o go-agent .
./go-agent --acp --local chat --workspace /path/to/project --trace-events

# 传统终端交互模式（完整保留 Stage 3~6 全部体验）
go run . --local chat --interactive
```

## ACP v1 协议支持一览

### Client → Agent 方法

| JSON-RPC Method | 类型 | 参数要点 | 响应 / 行为 |
| --- | --- | --- | --- |
| `initialize` | Request | `{ protocolVersion?, clientCapabilities?, clientInfo? }` | 协商 `protocolVersion: 1`，返回 `agentInfo`（`go-agent` `0.7.0`）、`agentCapabilities`（`loadSession: true`、`embeddedContext: true`、`sessionCapabilities.list: {}`）与 `authMethods: []` |
| `session/new` | Request | `{ cwd?, mcpServers? }` | 校验工作目录（省略时回退默认 workspace），装配插件/Hooks/MCP/SubAgent 并保存初始 `SessionRecord`，返回 `{ sessionId }` |
| `session/list` | Request | `{ cwd? }` | 合并 `SessionStore.List()` 与当前活跃会话元数据，按更新时间倒序返回 `{ sessions: [{ sessionId, cwd, title, updatedAt }] }` |
| `session/load` | Request | `{ sessionId, cwd?, mcpServers? }` | 从磁盘恢复 `SessionRecord`（自动重置审批授权缓存），先通过 `session/update` 重放历史 `user_message_chunk` / `agent_message_chunk`，再返回 `{ sessionId }` |
| `session/prompt` | Request | `{ sessionId, prompt: [{ type: "text"\|"resource", ... }] }` | 在独立 goroutine 运行，流式推送 `session/update`，必要时发起 `session/request_permission`，返回 `{ stopReason: "end_turn" \| "cancelled" \| "max_turn_requests" }` |
| `session/cancel` | Notification / Request | `{ sessionId }` | 立即触发活跃轮次的 `turnCancel()`，瞬时唤醒权限等待并回滚未提交历史，使 `session/prompt` 返回 `{ stopReason: "cancelled" }` |
| `session/close` | Request | `{ sessionId }` | 取消该会话活跃轮次、从活跃表移除并优雅关闭会话级 `McpManager`，返回 `{}` |

### Agent → Client 通知与双向请求

| JSON-RPC Method | 方向与类型 | 载荷要点 |
| --- | --- | --- |
| `session/update` | Agent → Client 通知 | `agent_message_chunk`（流式文本增量）、`user_message_chunk`（`session/load` 重放）、`tool_call`（`tool_before`：`toolCallId`, `title`, `name`, `kind`, `status: "pending"`, `rawInput`）、`tool_call_update`（`tool_after`：`status: "completed"\|"failed"`, `content`） |
| `session/request_permission` | Agent → Client 请求 | 携带 `sessionId`、`toolCall` 与 3 个选项（`allow_once` / `allow_always` / `reject_once`）；仅当客户端回复 `outcome: { outcome: "selected", optionId: "allow_once" \| "allow_always" }` 时放行，其余情况一律 **fail-closed 拒绝** |

### 双向 `stdio` JSON-RPC 2.0 交互流程

```text
External ACP Client (T3 Code / Zed / CLI)             go-agent --acp (AcpServer)
=========================================             ==========================
  --- initialize (id=1) ----------------------------> 协商 protocolVersion=1 & capabilities
  <-- result { protocolVersion: 1, ... } ------------

  --- session/new { cwd, mcpServers } (id=2) -------> 装配 Agent + Plugins + MCP + SubAgent
  <-- result { sessionId } --------------------------

  --- session/prompt { sessionId, prompt } (id=3) --> 启动独立 goroutine 执行 SendWithContext
  <-- session/update (tool_call: pending) -----------   (主读循环保持畅通!)
  <-- session/request_permission (id=1) -------------   高风险工具触发双向权限请求
  --- result { outcome: selected, allow_once } ----->   主读循环投递至 pendingResponses[1]
  <-- session/update (tool_call_update: completed) --   工具执行完毕 + Hook 脱敏 + 审计日志
  <-- session/update (agent_message_chunk) ----------   模型流式文本增量
  <-- result { stopReason: "end_turn" } -------------   保存 SessionRecord 并返回结束原因

  --- session/cancel { sessionId } (notification) --> 任意时刻取消 -> turnCancel() -> stopReason="cancelled"
  --- session/close { sessionId } (id=4) -----------> 关闭会话级 MCP 子进程并释放资源
```

## 接入外部 Coding Agent 客户端示例

先在 `go-agent/` 目录构建可执行文件（避免外部客户端重复触发 `go run` 编译延迟）：

```sh
go build -o /usr/local/bin/go-coding-agent .
```

### 1. Zed Editor（`~/.config/zed/settings.json`）

```json
{
  "agent_servers": {
    "Go Coding Agent": {
      "command": "/usr/local/bin/go-coding-agent",
      "args": ["--acp", "--local", "chat", "--trace-events"],
      "env": {
        "LOCAL_BASE_URL": "http://127.0.0.1:18354/v1",
        "LOCAL_MODEL": "local/qwen4"
      }
    }
  }
}
```

### 2. T3 Code / 通用 ACP 客户端命令配置

```json
{
  "name": "go-agent",
  "command": "/usr/local/bin/go-coding-agent",
  "args": [
    "--acp",
    "--local",
    "chat",
    "--base-url", "http://127.0.0.1:18354/v1",
    "--model", "local/qwen4",
    "--audit-log", "/tmp/go-agent-acp-audit.jsonl"
  ]
}
```

> 使用云端 OpenAI / Anthropic 模型时，去掉 `--local chat`，通过 `OPENAI_API_KEY` + `OPENAI_MODEL` 或 `ANTHROPIC_API_KEY` + `ANTHROPIC_MODEL` 启动即可；如需全自动演示免弹窗，可附加 `--auto-approve`（安全护栏插件 `safety-guard` 仍会拦截破坏性 Shell 命令与敏感文件写入）。

### 3. CLI 管道快速冒烟验证

```sh
printf '%s\n%s\n' \
  '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}' \
  '{"jsonrpc":"2.0","id":2,"method":"session/list","params":{}}' \
  | go run . --acp --local chat
```

### CLI 参数一览（Stage 7 新增与继承）

| 参数 | 说明 | 默认值 |
| --- | --- | --- |
| `--acp` | 启动标准 ACP v1 `stdio` JSON-RPC 2.0 服务端（所有日志走 `stderr`，`stdout` 专用于 JSON-RPC 帧） | 关闭 |
| `--local [chat\|responses\|anthropic]` | 使用本地兼容模型端点（默认对接 Splash `127.0.0.1:18354/v1`） | 关闭 |
| `--base-url <url>` / `--model <model>` | 覆盖模型服务地址与模型名 | 见环境变量/Splash 默认值 |
| `--workspace <dir>` | 默认工作目录沙箱（ACP 模式中可被 `session/new` 的 `cwd` 按会话覆盖） | `.` |
| `--mcp-config <file>` | 显式加载 MCP JSON 配置（省略时自动探测 `<cwd>/.agent/mcp.json`） | 自动探测 `.agent/mcp.json` |
| `--hooks <file>` | 显式加载外部 Shell Hook 配置（省略时自动探测 `<cwd>/.agent/hooks.json`） | 自动探测 `.agent/hooks.json` |
| `--max-concurrency <n>` | `TaskScheduler` 默认最大并发 SubAgent 数（`1~5`） | `3` |
| `--auto-approve` | 自动放行非只读工具审批（跳过 ACP `session/request_permission` 弹窗，但保留 `safety-guard` 护栏） | 关闭 |
| `--trace-events` | 启用 `console-tracer` 插件，将事件轨迹实时输出到 `stderr` | 关闭 |
| `--audit-log <file>` | 以 JSONL 格式记录每次工具调用审计日志 | 关闭 |

## 从 Java 对照阅读

`main.go` → `acp.go` → `agent.go` → `session.go` → `mcp.go` → `subagent.go` → `events.go` → `hooks.go` → `plugins.go` → `context.go` → `tools.go` → `client.go`

- **ACP 并发模型（`acp.go`）**：对应 Java 中主线程读 `stdin` + `ExecutorService` 执行 `session/prompt` + `ConcurrentHashMap<Long, CompletableFuture<JsonNode>>` 关联双向 `session/request_permission` 响应；Go 中直接用 `bufio.Scanner` 主循环 + `go func()`（`sync.WaitGroup` 追踪）+ `map[string]chan acpPendingResponse` + `select { case resp := <-ch: ... case <-ctx.Done(): ... }` 实现。
- **取消与事务回滚（`agent.go`）**：`context.Context` 对应 Java 的 `AtomicBoolean cancelled` / `Thread.interrupt()` 协作取消信号；`pending := slices.Clone(a.history)` 保证取消时直接丢弃未提交消息，磁盘 `SessionStore` 完好无损。
- **零新增外部依赖**：整个 `go-agent` 仍只依赖官方 `openai-go` 与 `anthropic-sdk-go`，ACP、MCP、SubAgent、EventBus、Hooks、SessionStore 与沙箱工具全部由 Go 标准库纯手写实现。

## 测试

```sh
gofmt -l .
go vet ./...
go test -race -v -count=1 ./...
go run .
SPLASH_TEST=1 go test -v -count=1 ./...
```

前四条无需真实 API Key，开启 Go 竞态检测器（`-race`）完整覆盖 Stage 1~7 全部单元测试（ACP 握手、流式推送、工具更新、双向权限审批 `allow_once` / `allow_always` / fail-closed 拒绝、跨 `AcpServer` 实例 `session/list` + `session/load` 历史重放与续聊、`session/cancel` 即时打断权限等待与事务回滚、`session/close`、JSON-RPC 标准错误码、MCP、SubAgent、Events/Hooks、Session/Context 与沙箱工具）。
