# Java Coding Agent

> **当前分支：`stage-7-acp-server`（第七阶段：标准 ACP v1 双向 stdio JSON-RPC 2.0 服务端，接入外部 Coding Agent 客户端）**
>
> **与上一阶段（`stage-6-mcp-subagent`）的区别与强化点**：
> - **协作式轮次取消与步数上限精确分类（`TurnCancelledException` + `MaxStepsExceededException`）**：
>   - 为 `Agent.send(..., BooleanSupplier isCancelled)` 与 `AgentLoop.run(..., BooleanSupplier isCancelled)` 增加协作式取消检查（兼容 `Thread.isInterrupted()`），在自动压缩前/后、每步 LLM 调用前后、流式回调期间、权限审批前后、工具执行后与最终提交前均即时响应取消信号；取消后自动丢弃未提交的内存历史与 Token 统计，绝不污染磁盘上的 `SessionStore` 会话文件。
>   - 新增 `MaxStepsExceededException`（继承自 `IllegalStateException`，100% 保持既有 API 与测试向后兼容），使 ACP Server 能将步数耗尽精确映射为 `stopReason = "max_turn_requests"`；同时为 `ApprovalRequest` 补充向后兼容的 `toolUseId` 字段，并为 `tool_before` / `tool_after` 事件补充 `input`、`summary`、`outputPreview`（已由 `secret-redactor` 脱敏），驱动实时结构化工具状态推送。
> - **标准 ACP v1 双向 stdio JSON-RPC 2.0 服务端（`io.github.x03b5.agent.acp` 包）**：
>   - `AcpServer` 基于换行分隔 JSON-RPC 2.0（NDJSON）实现双向通信：主读取循环位于调用线程，`session/prompt` 异步派发到 Java 25 虚拟线程（`Executors.newVirtualThreadPerTaskExecutor()`），确保主读取循环持续畅通以实时接收客户端返回的 `session/request_permission` 响应与 `session/cancel` 取消通知。
>   - 完整实现 `initialize`、`session/new`、`session/list`、`session/load`（支持历史 `user_message_chunk` / `agent_message_chunk` 回放）、`session/prompt`（实时流式 `agent_message_chunk` + `tool_call` + `tool_call_update`）、`session/cancel`（通知/请求双支持）与 `session/close`，并严格遵循 JSON-RPC 2.0 错误码（`-32700` / `-32601` / `-32602` / `-32603`）。
>   - **双向权限审批桥接（默认 fail-closed）**：未开启 `--auto-approve` 时，所有非只读工具与高风险 MCP 工具将通过 Agent → Client 反向请求 `session/request_permission` 向客户端弹窗审批（`allow_once` / `allow_always` / `reject_once`）；任何拒绝、取消、未知 `optionId`、错误或超时均严格映射为 `DENY`。
>   - **完整继承 Stage 3–6 全套能力**：每个 ACP 会话均独立绑定 `cwd` 沙箱、官方 OpenAI/Anthropic SDK、`SessionStore`、`ContextCompactor`、`EventBus`、`HookRegistry`、`SafetyGuardPlugin`、`SecretRedactorPlugin`、`.agent/hooks.json`、`.agent/mcp.json` + 客户端传入 `mcpServers`，以及虚拟线程并发 `SubAgentPlugin`。
> - **CLI `--acp` 模式与升级版离线演示**：
>   - 新增 `--acp` 启动参数（所有状态与 `--trace-events` 诊断日志严格输出到 `stderr`，零污染 `stdout` 协议流），兼容全部 Stage 4–6 参数。
>   - 无参数离线演示在保留 Stage 6 真实 stdio MCP + 并发 SubAgent 全链路演练的基础上，新增 **Stage 7 ACP v1 内存管道回环演示**（`initialize` → `session/new` → `session/prompt` + 双向 `session/request_permission` → `session/list` → `session/load` → `session/close`）。

## 分支演进路径

可按学习顺序切换各阶段分支对照阅读（`main` 持续跟踪最新生产主线）：

`stage-1-basic-loop` → `stage-2-multi-protocol` → `stage-3-tools-approval` → `stage-4-session-context` → `stage-5-events-hooks` → `stage-6-mcp-subagent` → `stage-7-acp-server`

| 分支 | 关注重点 | 核心新增能力 |
| --- | --- | --- |
| `stage-1-basic-loop` | Stage 1 · Mini Agent 起步：单轮单协议 Agent Loop 与基础工具调用 | JDK `HttpClient` + Jackson 极简实现 |
| `stage-2-multi-protocol` | 理解三大协议格式、SSE 逐帧解析、多轮上下文与 HTTP 重试原理 | 手写 OkHttp + `SseReader` + 协议 DTO + `RetryPolicy` |
| `stage-3-tools-approval` | 理解 Coding Agent 文件/Shell 工具、工作目录沙箱与风险分级审批 | `Workspace`、6 工具与 `ToolApprover` |
| `stage-4-session-context` | 官方 SDK 生产化、可观测性与长会话持久化/上下文压缩 | 官方 `openai-java` + `anthropic-java`、`SessionStore`、`ContextCompactor`、`JsonlAuditLogger` |
| `stage-5-events-hooks` | 事件总线、插件扩展体系、前后置 Hook 管道与外部声明式 Shell Hook | `EventBus`、`HookRegistry`、`ShellHookLoader`、`PluginManager`、`SafetyGuardPlugin`、`SecretRedactorPlugin`、`ConsoleTracerPlugin` |
| `stage-6-mcp-subagent` | MCP（stdio JSON-RPC 2.0）外部工具集成、SubAgent 隔离委派与虚拟线程并发任务调度 | `McpStdioClient`、`McpManager`、`McpConfigLoader`、`McpToolAdapter`、`SubAgentRunner`、`TaskScheduler`、`SubAgentPlugin` |
| **`stage-7-acp-server`（当前）** | 标准 ACP v1 双向 stdio JSON-RPC 2.0 服务端、协作式轮次取消与外部客户端接入 | `AcpServer`、`AcpProtocol`、`AcpServerConfig`、`AcpSessionFactory`、`AcpSessionRuntime`、`TurnCancelledException`、`MaxStepsExceededException`、`--acp` |

## ACP v1 协议方法与交互流

### 支持的 JSON-RPC 2.0 方法一览

| 方向 | 方法 | 形式 | 说明 |
| --- | --- | --- | --- |
| Client → Agent | `initialize` | Request | 协商 `protocolVersion: 1`，返回 `agentInfo`（`java-agent` `0.7.0`）与 `agentCapabilities`（`loadSession: true`、`embeddedContext: true`、`sessionCapabilities.list: {}`） |
| Client → Agent | `session/new` | Request | 校验 `cwd`（缺省回退默认工作目录），连接工作区 `.agent/mcp.json` 与可选 `mcpServers`，保存初始会话并返回 `{ sessionId }` |
| Client → Agent | `session/list` | Request | 合并磁盘 `SessionStore` 与内存活跃会话，按更新时间倒序返回 `{ sessions: [{ sessionId, cwd, title, updatedAt }] }` |
| Client → Agent | `session/load` | Request | 恢复持久化 `SessionRecord`，先通过 `session/update` 回放 `user_message_chunk` / `agent_message_chunk` 历史，再返回 `{ sessionId }` |
| Client → Agent | `session/prompt` | Request | 在虚拟线程中异步执行对话（支持 `text` / `resource` 内容块与字符串），流式推送 `session/update`，完成后返回 `{ stopReason: "end_turn" \| "cancelled" \| "max_turn_requests" }` |
| Client → Agent | `session/cancel` | Notification / Request | 标记活跃轮次取消、立即唤醒挂起的权限审批 Future 并中断执行线程，使 `session/prompt` 返回 `stopReason: "cancelled"` 且回滚未提交状态 |
| Client → Agent | `session/close` | Request | 取消活跃轮次（如有）、移除会话并关闭会话级 MCP 子进程，返回 `{}` |
| Agent → Client | `session/update` | Notification | 实时推送 `agent_message_chunk`、`user_message_chunk`、`tool_call`（`pending`）与 `tool_call_update`（`completed` / `failed`） |
| Agent → Client | `session/request_permission` | Request | 非只读工具执行前向客户端发起交互审批（`allow_once` / `allow_always` / `reject_once`），严格 fail-closed |

### 双向通信时序图

```mermaid
sequenceDiagram
    participant Client as ACP Client (T3 Code / Zed / CLI)
    participant Reader as AcpServer Reader Loop (stdio)
    participant Worker as Prompt Virtual Thread (AgentLoop)

    Client->>Reader: initialize
    Reader-->>Client: { protocolVersion: 1, agentInfo, agentCapabilities }

    Client->>Reader: session/new { cwd, mcpServers? }
    Reader-->>Client: { sessionId }

    Client->>Reader: session/prompt { sessionId, prompt }
    Reader->>Worker: 派发虚拟线程执行（Reader 保持不阻塞）

    Worker-->>Client: session/update (tool_call: status=pending)
    Worker-->>Client: session/request_permission (id=1, options=[allow_once, allow_always, reject_once])
    Note over Worker: 挂起等待 CompletableFuture（或 session/cancel）

    Client->>Reader: JSON-RPC Response (id=1, outcome=selected, optionId=allow_once)
    Reader->>Worker: resolve pending Future
    Worker-->>Client: session/update (tool_call_update: status=completed)
    Worker-->>Client: session/update (agent_message_chunk: delta...)
    Worker-->>Client: Response { stopReason: "end_turn" }

    Client->>Reader: session/close { sessionId }
    Reader-->>Client: {} (关闭会话级 MCP 子进程)
```

## 核心架构与阅读顺序

1. `acp/AcpProtocol.java` / `acp/AcpServerConfig.java` / `acp/AcpSessionRuntime.java` / `acp/AcpSessionFactory.java` / `acp/AcpServer.java`：ACP v1 协议编解码、双向 JSON-RPC 2.0 帧同步、虚拟线程异步 `session/prompt`、`CompletableFuture` 权限桥接与取消协调。
2. `TurnCancelledException.java` / `MaxStepsExceededException.java` / `Agent.java` / `AgentLoop.java` / `ApprovalRequest.java`：协作式取消检查、未提交状态回滚保护、步数上限异常细分与工具事件载荷增强。
3. `mcp/*` 与 `subagent/*`：Stage 6 原生 stdio MCP 客户端与虚拟线程并发 SubAgent 调度（完整接入每个 ACP 会话）。
4. `events/*` / `hooks/*` / `plugins/*`：Stage 5 事件总线、安全护栏、密钥脱敏与外部 Shell Hook。
5. `AgentContext.java`：`--acp` 启动入口、CLI 参数解析、交互式 REPL 与 Stage 7 离线双阶段演示。

## 运行环境要求

- **JDK 25**：项目使用 Java 25（`maven.compiler.release=25`，支持虚拟线程与 `IO.println` 等特性），仓库内附 `mise.toml` 方便统一工具链版本（可用 `mise exec -- mvn ...` 执行）。
- **Maven 3.9+**，**零额外外部依赖**（仅使用 JDK 25 + Jackson + 官方 `openai-java` / `anthropic-java` + JUnit 5）。
- **`shell` 工具与 Shell Hook 平台说明**：在 macOS / Linux 下直接通过 `/bin/sh -c` 执行命令；在 Windows 上建议在 **WSL** 或 **Git Bash** 环境中运行。

## 离线演示（无需 API Key）

无参数直接运行，自动在系统临时目录内依次执行：
1. **Stage 6 全链路演练**：真实 stdio `McpDemoServer` 握手与调用、`secret-redactor` 脱敏、`safety-guard` 拦截 `rm -rf /`、`run_parallel_tasks` 并发调度 2 个只读子代理并汇总 Token；
2. **Stage 7 ACP v1 回环演练**：通过内存双向管道连接真实 `AcpServer`，依次跑通 `initialize` → `session/new` → `session/prompt`（含流式 `agent_message_chunk`、`tool_call`、双向 `session/request_permission` 与 `tool_call_update`）→ `session/list` → `session/load`（历史回放）→ `session/close`：

```sh
mise exec -- mvn -q compile exec:java
```

## 接入外部 ACP 客户端与 CLI 示例

### 1. 先编译准备运行类路径（或直接通过 Maven 启动）

在将 `java-agent` 接入 T3 Code / Zed 等外部 ACP 客户端前，建议先执行一次编译，确保启动时 `stdout` 零构建噪音（`mvn -q` 仍可能在首次下载依赖时打印输出，提前编译可保持 `stdout` 100% 纯净的 JSON-RPC 2.0 帧）：

```sh
cd java-agent
mise exec -- mvn -q test-compile
```

### 2. 直接通过命令行启动 ACP Server（stdin/stdout NDJSON 联调）

```sh
# 对接本机 Splash 服务（http://127.0.0.1:18354/v1，模型 local/qwen4）
mise exec -- mvn -q exec:java -Dexec.args="--acp --local chat --workspace /path/to/project"

# 开启 stderr 实时事件追踪与审计日志（不影响 stdout JSON-RPC 流）
mise exec -- mvn -q exec:java -Dexec.args="--acp --local chat --trace-events --audit-log /tmp/acp-audit.jsonl"

# 单行管道快速烟雾测试（initialize 握手）
printf '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}\n' \
  | mise exec -- mvn -q exec:java -Dexec.args="--acp --local chat"
```

### 3. 接入 Zed（`~/.config/zed/settings.json`）

在 Zed 的 `agent_servers` 中将 `java-agent` 注册为自定义 ACP Agent：

```json
{
  "agent_servers": {
    "Java Coding Agent": {
      "type": "custom",
      "command": "mvn",
      "args": [
        "-q",
        "-f",
        "/abs/path/to/mini-agent/java-agent/pom.xml",
        "exec:java",
        "-Dexec.args=--acp --local chat"
      ],
      "env": {
        "LOCAL_BASE_URL": "http://127.0.0.1:18354/v1",
        "LOCAL_MODEL": "local/qwen4"
      }
    }
  }
}
```

### 4. 接入 T3 Code 或通用 ACP Client 配置

任意支持标准 ACP v1 stdio 传输的客户端（如 T3 Code 自定义 ACP Agent 配置），只需配置启动命令指向 `--acp`：

```json
{
  "name": "java-agent",
  "transport": "stdio",
  "command": "mvn",
  "args": [
    "-q",
    "-f",
    "/abs/path/to/mini-agent/java-agent/pom.xml",
    "exec:java",
    "-Dexec.args=--acp --local chat --max-concurrency 3"
  ],
  "env": {
    "LOCAL_BASE_URL": "http://127.0.0.1:18354/v1",
    "LOCAL_MODEL": "local/qwen4"
  }
}
```

> 若希望使用云端 Anthropic / OpenAI 模型而非本地 `--local`，移除 `--local chat` 并在 `env` 中配置 `AGENT_PROTOCOL`（`anthropic` / `chat` / `responses`）以及对应的 `ANTHROPIC_API_KEY` + `ANTHROPIC_MODEL` 或 `OPENAI_API_KEY` + `OPENAI_MODEL` 即可。

## CLI 参数一览

| 参数 | 说明 | 默认值 |
| --- | --- | --- |
| `--acp` | 启动标准 ACP v1 stdio JSON-RPC 2.0 服务端（状态与事件追踪仅输出到 `stderr`） | `false` |
| `--local` | 连接本地兼容模型服务（默认 Splash `http://127.0.0.1:18354/v1`，模型 `local/qwen4`） | `false` |
| `--base-url <url>` / `--model <name>` | 自定义模型端点与模型名（优先级高于环境变量） | 见 Splash 说明 |
| `--workspace <dir>` | 指定默认工作目录沙箱（ACP 会话未传 `cwd` 时回退此目录） | `.` |
| `--auto-approve` | 自动放行非只读工具与 MCP 工具（`safety-guard` Hook 仍生效；ACP 模式下跳过 `session/request_permission`） | `false` |
| `--session <id>` / `--session-dir <dir>` / `--resume` / `--max-context-tokens <n>` | 会话持久化与上下文预算控制 | `.agent/sessions` / `32000` |
| `--hooks <file>` / `--trace-events` / `--no-default-plugins` | Shell Hook、实时事件追踪与默认安全插件开关 | 自动探测 `.agent/hooks.json` |
| `--mcp-config <file>` / `--max-concurrency <n>` | MCP 配置与子代理并发上限（`1~5`） | 自动探测 `.agent/mcp.json` / `3` |
| `--audit-log <file>` / `--timeout <seconds>` / `--max-retries <n>` / `-h, --help` | JSONL 审计、SDK 超时重试与帮助 | `120s` / `3` |

## 测试

```sh
mise exec -- mvn test                         # 全部单元 + 集成 + ACP 双向回环测试（无需 API Key）
mise exec -- mvn -q compile exec:java         # Stage 7 离线演示（Stage 6 演练 + Stage 7 ACP 回环）
mise exec -- mvn test -Dsplash=true           # 额外运行三种协议的真实本地模型集成测试
```

测试类说明：
- **`AcpServerTest`**（Stage 7 新增）：全面验证 `initialize` 能力协商、`session/new` → `session/prompt`（嵌入式 `resource` 上下文 + 流式 `agent_message_chunk` + `tool_call` + `tool_call_update`）、双向 `session/request_permission`（`allow_once` / `allow_always` / `reject_once` / `cancelled` / 未知 `optionId` fail-closed）、跨全新 `AcpServer` 实例的 `session/list` 与 `session/load` 历史回放与续聊、`session/cancel` 中断审批并回滚未提交会话状态、`max_turn_requests`、`session/close`、标准 JSON-RPC 错误码（`-32700` / `-32601` / `-32602`）以及 `--acp` CLI 参数解析。
- **`McpClientTest` / `SubAgentSchedulerTest`**：Stage 6 真实 stdio MCP 集成、三协议嵌套 Schema 透传、SubAgent 隔离与有界并发调度回归测试。
- **`EventBusAndHooksTest` / `PluginTest` / `SessionStoreTest` / `ContextCompactorTest` / `LocalConfigTest` / `SdkClientsIntegrationTest` / `ObservabilityTest` / `ToolsTest` / `ApprovalTest` / `AgentLoopTest`**：Stage 1–5 全部回归测试。
