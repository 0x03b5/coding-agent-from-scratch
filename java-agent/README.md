# Java Coding Agent

> **当前分支：`stage-6-mcp-subagent`（第六阶段：MCP 客户端、SubAgent 委派与虚拟线程并发任务调度）**
>
> **与上一阶段（`stage-5-events-hooks`）的区别与强化点**：
> - **灵活 JSON Schema 透传（`AgentTool.rawInputSchema()` + 三协议官方 SDK 适配）**：在完全保持原有 `ToolSchema` 向后兼容的前提下，为 `AgentTool` 新增默认 `rawInputSchema()`；`OpenAiChatClient`、`OpenAiResponsesClient` 与 `AnthropicClient` 统一按通用 JSON Schema 树序列化工具参数，完整支持外部 MCP 工具任意 Schema 及 `run_parallel_tasks` 的嵌套数组对象（`tasks: array of objects`）。
> - **原生 stdio JSON-RPC 2.0 MCP 客户端（`mcp/` 包）**：
>   - `McpConfigLoader` 自动探测加载 `<workspaceRoot>/.agent/mcp.json`（或通过 `--mcp-config <file>` 显式指定），支持标准 `mcpServers` 格式（`command`、`args`、`env`、`timeout_seconds`）。
>   - `McpStdioClient`（`AutoCloseable`）基于 `ProcessBuilder` 与虚拟线程异步收发实现 `initialize` → `notifications/initialized` → `tools/list` → `tools/call` 全流程，按整型 `id` 关联响应，安全忽略 stderr 与无 `id` 服务端通知，强制单次调用超时并在退出时清理子进程。
>   - `McpManager` + `McpToolAdapter` 将远端工具以 **`mcp__<serverName>__<toolName>`** 命名空间注册进 `PluginManager`；`readOnlyHint == true` 映射为 `ToolRisk.READ_ONLY`，其余默认为 `ToolRisk.EXEC`，统一纳入 `before_tool` / `after_tool` Hook（含 `safety-guard` 与 `secret-redactor`）、`ToolApprover`、`EventBus` 与 `JsonlAuditLogger`。
> - **隔离 SubAgent 委派与 Java 25 虚拟线程有界并发调度（`subagent/` 包）**：
>   - `SubAgentRunner` 为每次子任务创建**独立上下文的子 `Agent`**（全新历史、按 `research` / `reviewer` / `implementer` 角色定制系统提示、步数上限默认 6 / 最大 8），共享父级 `EventBus`、`HookRegistry` 与 `AuditLogger`，并强制执行**递归深度守卫**（子代理永不获得 `delegate_task` 或 `run_parallel_tasks`）。
>   - 默认只读安全边界：`allow_write=false` 仅暴露只读工具（`runtime_version`、`list_files`、`read_file`）；`allow_write=true` 虽开放写入与 Shell 工具，但仍强制走父级 `ToolApprover`（默认 fail-closed）与安全 Hook。
>   - `TaskScheduler` 使用 Java 25 虚拟线程（`Executors.newVirtualThreadPerTaskExecutor()`）+ `Semaphore(maxConcurrency)` 实现有界并发（默认 `3`，上限 `5`），结果严格按输入顺序返回，单个子任务失败绝不影响同批次兄弟任务；同时自动汇总子代理 Token 消耗到父级 `Agent.recordExternalUsage(...)`（`/usage`）并发布 `subagent_start` / `subagent_end` 生命周期事件。
>   - 内置 `SubAgentPlugin`（`subagent-orchestrator`）自动注册 `delegate_task` 与 `run_parallel_tasks` 两项工具。
> - **CLI 与 REPL 观测增强**：新增 `--mcp-config <file>`、`--max-concurrency <n>`、`--help` 参数与 `/mcp`、`/tasks [n]` 交互命令，同时完整保留 Stage 3–5 的文件/Shell 沙箱、官方 SDK、会话持久化、上下文压缩、事件总线、插件与 Shell Hook 能力。

## 分支演进路径

可按学习顺序切换各阶段分支对照阅读（`main` 持续跟踪最新生产主线）：

`stage-1-basic-loop` → `stage-2-multi-protocol` → `stage-3-tools-approval` → `stage-4-session-context` → `stage-5-events-hooks` → `stage-6-mcp-subagent`

| 分支 | 关注重点 | 核心新增能力 |
| --- | --- | --- |
| `stage-1-basic-loop` | Stage 1 · Mini Agent 起步：单轮单协议 Agent Loop 与基础工具调用 | JDK `HttpClient` + Jackson 极简实现 |
| `stage-2-multi-protocol` | 理解三大协议格式、SSE 逐帧解析、多轮上下文与 HTTP 重试原理 | 手写 OkHttp + `SseReader` + 协议 DTO + `RetryPolicy` |
| `stage-3-tools-approval` | 理解 Coding Agent 文件/Shell 工具、工作目录沙箱与风险分级审批 | `Workspace`、6 工具与 `ToolApprover` |
| `stage-4-session-context` | 官方 SDK 生产化、可观测性与长会话持久化/上下文压缩 | 官方 `openai-java` + `anthropic-java`、`SessionStore`、`ContextCompactor`、`JsonlAuditLogger` |
| `stage-5-events-hooks` | 事件总线、插件扩展体系、前后置 Hook 管道与外部声明式 Shell Hook | `EventBus`、`HookRegistry`、`ShellHookLoader`、`PluginManager`、`SafetyGuardPlugin`、`SecretRedactorPlugin`、`ConsoleTracerPlugin` |
| **`stage-6-mcp-subagent`（当前）** | MCP（stdio JSON-RPC 2.0）外部工具集成、SubAgent 隔离委派与虚拟线程并发任务调度 | `McpStdioClient`、`McpManager`、`McpConfigLoader`、`McpToolAdapter`、`SubAgentRunner`、`TaskScheduler`、`SubAgentPlugin`（`delegate_task` / `run_parallel_tasks`） |

## 核心架构与阅读顺序

1. `mcp/McpServerConfig.java` / `McpConfigLoader.java` / `McpStdioClient.java` / `McpToolAdapter.java` / `McpManager.java` / `McpDemoServer.java`：stdio JSON-RPC 2.0 握手、工具发现、命名空间适配、风险映射与子进程清理。
2. `subagent/SubAgentTask.java` / `SubAgentResult.java` / `TaskRecord.java` / `SubAgentRunner.java` / `TaskScheduler.java` / `DelegateTaskTool.java` / `RunParallelTasksTool.java` / `SubAgentPlugin.java`：子代理上下文隔离、角色提示词、递归深度守卫、Token Roll-up 与虚拟线程有界并发调度。
3. `dto/ToolSchema.java` / `tools/AgentTool.java` / `OpenAiChatClient.java` / `OpenAiResponsesClient.java` / `AnthropicClient.java`：`rawInputSchema()` 灵活 JSON Schema 透传与三协议官方 SDK 适配。
4. `events/AgentEvent.java` / `events/EventBus.java` / `hooks/*` / `plugins/*`：9 类统一生命周期事件（含 `subagent_start` / `subagent_end`）、Hook 管道与安全插件。
5. `AgentLoop.java` / `Agent.java` / `SessionStore.java` / `ContextCompactor.java` / `AgentContext.java`：可配置步数上限、线程安全外部 Token 汇总、CLI/REPL 与 Stage 6 离线演示入口。

## 运行环境要求

- **JDK 25**：项目使用 Java 25（`maven.compiler.release=25`，支持虚拟线程与 `IO.println` 等特性），仓库内附 `mise.toml` 方便统一工具链版本（可用 `mise exec -- mvn ...` 执行）。
- **Maven 3.9+**，**零额外外部依赖**（仅使用 JDK 25 + Jackson + 官方 `openai-java` / `anthropic-java` + JUnit 5；离线演示与单元测试内置纯 Java `McpDemoServer`，不依赖 Python 或 Node.js）。
- **`shell` 工具与 Shell Hook 平台说明**：在 macOS / Linux 下直接通过 `/bin/sh -c` 执行命令；在 Windows 上建议在 **WSL** 或 **Git Bash** 环境中运行。

## 内置工具一览

| 工具名 | 风险级别 | 默认审批行为 | 功能与边界 |
| --- | --- | --- | --- |
| `runtime_version` | `READ_ONLY` | 自动放行 | 返回当前 `Runtime.version()`（不接受任何参数） |
| `list_files` | `READ_ONLY` | 自动放行 | 列出工作目录内指定子目录（默认 `.`）的非隐藏条目，按字典序最多 50 项，目录追加 `/` |
| `read_file` | `READ_ONLY` | 自动放行 | 按行号（`1: ...`）读取 UTF-8 文本，支持 `offset`（默认 1）、`limit`（默认 200），单次上限 16KB |
| `write_file` | `WRITE` | 需要审批 | 在工作目录内创建或覆盖 UTF-8 文本文件（自动创建父目录），返回字节与行数摘要 |
| `edit_file` | `WRITE` | 需要审批 | 精确替换唯一匹配片段（`old_text` 非空；0 匹配或多重匹配直接报错） |
| `shell` | `EXEC` | 需要审批 | 在 `workspaceRoot` 内通过 `/bin/sh -c` 执行命令，`timeout_seconds` 默认 15（上限 60），超时强杀，合并 stdout/stderr 截断至 8KB |
| `delegate_task` | `READ_ONLY` | 自动放行（子写入走父审批） | 委派单条任务给隔离子代理（默认只读；`allow_write=true` 时子代理内每次写/命令操作仍走父级 `ToolApprover` 与 Hook） |
| `run_parallel_tasks` | `READ_ONLY` | 自动放行（子写入走父审批） | 以有界并发调度 1~8 项隔离子代理任务（默认最大并发 3，上限 5），保序返回并隔离单任务故障 |
| `mcp__<server>__<tool>` | `READ_ONLY` / `EXEC` | 取决于 `readOnlyHint` | 通过 `.agent/mcp.json` 或 `--mcp-config` 动态发现的外部 MCP 工具，统一经过 Hook、审批、事件与审计 |

## 离线演示（无需 API Key）

无参数直接运行，会在系统临时目录内执行完整的 Stage 6 离线演示（自动清理 MCP 子进程与临时目录）：
1. 启动纯 Java 本地 `McpDemoServer`，完成真实的 stdio JSON-RPC 2.0 握手并调用 `mcp__demo__word_count`（完整经过 `EventBus` 与 Hook）；
2. 验证 `secret-redactor` 脱敏 `README.txt` 中的模拟密钥、`safety-guard` 在审批前拦截 `rm -rf /`；
3. 调用 `run_parallel_tasks` 并发调度 2 个只读子代理（`research` + `reviewer`）检查文档与源码，并将子代理 Token 自动汇总到父级 `/usage`；
4. 打印 `/mcp`、`/tasks`、`/plugins`、`/usage`、包含 `subagent_start` / `subagent_end` 的事件时间线与 JSONL 审计日志：

```sh
mvn -q compile exec:java
```

## Splash 说明

**Splash** 是面向 macOS / Apple Silicon 的本机推理服务，默认监听 `http://127.0.0.1:18354/v1`，并在同一端口同时兼容 **OpenAI Chat Completions**、**OpenAI Responses** 和 **Anthropic Messages** 三种协议。因此本仓库将 Splash 设为 `--local` 模式的默认预设（地址 `http://127.0.0.1:18354/v1`，模型 `local/qwen4`，占位密钥 `"local"`），方便在单台开发机上零配置体验三种协议。

```sh
# 任选一条，进入交互式流式对话（自动探测 .agent/mcp.json 与 .agent/hooks.json）
mvn -q compile exec:java -Dexec.args="--local chat"
mvn -q compile exec:java -Dexec.args="--local responses"
mvn -q compile exec:java -Dexec.args="--local anthropic"

# 显式指定 MCP 配置、并发上限与事件追踪
mvn -q compile exec:java -Dexec.args="--local chat --mcp-config .agent/mcp.json --max-concurrency 4 --trace-events"

# 查看完整帮助信息
mvn -q compile exec:java -Dexec.args="--help"
```

## MCP 配置示例（`.agent/mcp.json`）

在工作目录放置 `.agent/mcp.json`（或通过 `--mcp-config <file>` 指定）即可接入任意符合 stdio JSON-RPC 2.0 规范的外部 MCP Server：

```json
{
  "mcpServers": {
    "filesystem": {
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-filesystem", "."],
      "env": {
        "NODE_ENV": "production"
      },
      "timeout_seconds": 15
    }
  }
}
```

接入后的工具会自动命名为 `mcp__<serverName>__<toolName>`：
- 当远端工具声明 `annotations.readOnlyHint = true` 时，本地风险级别为 `ToolRisk.READ_ONLY`；
- 否则默认为 `ToolRisk.EXEC`，执行前必须经过 `before_tool` Hook 与 `ToolApprover` 审批，执行后输出同样会经过 `secret-redactor` 等 `after_tool` Hook 并写入事件总线与 JSONL 审计日志。

## SubAgent 与并发调度架构

- **上下文隔离**：每个子代理都拥有全新 `history` 与按角色定制的系统提示（`research` / `reviewer` / `implementer`），避免大量调研中间步骤污染父代理上下文窗口。
- **双层安全边界**：
  - **递归深度守卫**：子代理工具清单显式排除 `delegate_task` 与 `run_parallel_tasks`，防止无限递归派生。
  - **最小权限默认只读**：`allow_write` 默认为 `false`（仅 `runtime_version`、`list_files`、`read_file`）；显式开启 `allow_write=true` 时，子代理共享父级 `HookRegistry`（`safety-guard` / `secret-redactor`）与 `ToolApprover`（默认 fail-closed）。
- **虚拟线程有界并发**：`TaskScheduler` 使用 `Executors.newVirtualThreadPerTaskExecutor()` + `Semaphore(maxConcurrency)`（默认 3，上限 5，单批最多 8 项任务）并发调度子代理；结果按输入顺序稳定返回，单任务异常自动隔离，子代理 Token 消耗线程安全地 Roll-up 回父级 `/usage`。

## CLI 参数与 REPL 命令

### 新增 Stage 6 CLI 参数（兼容全部 Stage 4–5 参数）

| 参数 | 说明 | 默认值 |
| --- | --- | --- |
| `--mcp-config <file>` | 显式加载 MCP 配置文件（未指定时自动探测 `<workspaceRoot>/.agent/mcp.json`） | 自动探测 `.agent/mcp.json` |
| `--max-concurrency <n>` | 子代理并发调度上限（`1~5`） | `3` |
| `-h`, `--help` | 打印完整 CLI 参数与 REPL 命令说明 | - |
| `--hooks <file>` | 显式加载外部 Shell Hook 配置文件（未指定时自动探测 `<workspaceRoot>/.agent/hooks.json`） | 自动探测 `.agent/hooks.json` |
| `--trace-events` | 启用内置 `console-tracer` 插件，将实时生命周期事件输出到 `stderr` | `false` |
| `--no-default-plugins` | 禁用默认内置的 `safety-guard` 与 `secret-redactor` 插件 | `false` |
| `--session <id>` / `--session-dir <dir>` / `--resume` / `--max-context-tokens <n>` | 会话持久化与上下文预算控制 | 见 Stage 4 |

### REPL 交互命令

- `/mcp`：查看已连接的 MCP Server 状态（版本号、连接状态、工具数量、错误信息）以及所有已注册的 `mcp__<server>__<tool>` 工具列表。
- `/tasks [n]`：查看近期通过 `delegate_task` 与 `run_parallel_tasks` 执行的子代理任务历史（角色、只读/读写模式、成败状态、Token 消耗与耗时）。
- `/plugins`：查看已加载插件（含 `subagent-orchestrator`）、已注册工具（含 MCP 与子代理工具）、Hook 与事件监听器统计。
- `/events [n]`：打印最近记录的生命周期事件时间线（含 `subagent_start` / `subagent_end`）。
- `/usage`：打印当前会话 ID、累计请求数/Token/耗时（已汇总子代理 Token Roll-up）与上下文预算估算。
- `/compact` / `/sessions` / `/save` / `/load <id>` / `/reset` / `/exit`：上下文压缩、会话持久化管理与退出（退出时自动关闭全部 MCP 子进程）。

## 测试

```sh
mvn test                         # 单元测试 + 本机回环 HTTP / 真实 stdio MCP 集成测试，无需 API Key
mvn -q compile exec:java         # Stage 6 离线演示（真实 MCP stdio + 并发 SubAgent + Hook + 事件时间线）
mvn test -Dsplash=true           # 额外运行三种协议的真实本地模型集成测试（支持 LOCAL_BASE_URL / LOCAL_MODEL）
```

测试类说明：
- `McpClientTest`：验证真实 stdio JSON-RPC 2.0 握手（`initialize` → `tools/list` → `tools/call`）、`.agent/mcp.json` 加载、`readOnlyHint` 风险分类、`isError` 与超时保护、`close()` 进程清理、MCP 工具经过 `SecretRedactorPlugin` / `ToolApprover` / `EventBus` / `JsonlAuditLogger` 以及三大 SDK 协议对任意嵌套 MCP 与 `run_parallel_tasks` JSON Schema 的完整序列化。
- `SubAgentSchedulerTest`：验证 `delegate_task` 上下文隔离、默认只读阻止 `write_file`、`allow_write=true` 继承父审批与 `SafetyGuardPlugin`、递归深度守卫、Token 汇总到父级 `SessionUsage`、`subagent_start` / `subagent_end` 事件、`TaskScheduler` 并发峰值严格受控（`<= maxConcurrency`）、结果保序、兄弟任务故障隔离、`/tasks` 历史记录以及 `--mcp-config` / `--max-concurrency` / `--help` 参数解析。
- `EventBusAndHooksTest`、`PluginTest`、`SessionStoreTest`、`ContextCompactorTest`、`LocalConfigTest`、`SdkClientsIntegrationTest`、`ObservabilityTest`、`ToolsTest`、`ApprovalTest`、`AgentLoopTest`：全部 Stage 1–5 核心回归测试。
