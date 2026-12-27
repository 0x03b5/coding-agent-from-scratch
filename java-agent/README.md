# Java Coding Agent

> **当前分支：`stage-5-events-hooks`（第五阶段：事件总线、插件机制与 Hook）**
>
> **与上一阶段（`stage-4-session-context`）的区别与强化点**：
> - **强类型生命周期事件总线（`events/EventBus` + `AgentEvent`）**：在 `Agent` 与 `AgentLoop` 关键节点同步发布统一的 7 类事件（`turn_start`、`llm_request`、`llm_response`、`tool_before`、`tool_after`、`compaction`、`turn_end`）；内置 50 条环形缓冲区供 `/events` 随时回溯；返回 `AutoCloseable & Runnable` 退订句柄，并严格隔离监听器异常（故障订阅者绝不会拖垮 `AgentLoop`）。
> - **工具执行前后 Hook 管道（`hooks/HookRegistry` + `BeforeToolHook` / `AfterToolHook` + `HookDecision`）**：在工具调用链路中按 `tool_before` → `beforeTool`（支持 `allow()` / `allowWithInput(JsonNode)` / `block(reason)`）→ 权限审批 → 工具执行 → `afterTool`（检查/脱敏/转换输出）→ `tool_after` 顺序执行；被 `beforeTool` 拦截的调用不触发审批与执行，记录 `ApprovalDecision.BLOCKED_BY_HOOK` 审计事件并将拦截原因回填给模型。
> - **外部声明式 Shell Hook（`hooks/ShellHookLoader`）**：自动加载 `<workspaceRoot>/.agent/hooks.json`（或通过 `--hooks <file>` 显式指定），按工具名或 `*` 匹配，经 stdin 传递 JSON 上下文并在工作目录内带超时运行；支持 exit 0 放行/JSON 决策替换、exit 2 直接拦截，其他非零退出或超时均采用 fail-open 避免阻断 Agent。
> - **可插拔插件体系与内置安全插件（`plugins/AgentPlugin` / `PluginContext` / `PluginManager`）**：插件可统一注册新 `AgentTool`（自动透传给 `LlmClient` 与 `AgentLoop`）、事件监听与前后 Hook；默认内置 `safety-guard`（拦截 `rm -rf /`、`rm -rf ~`、`mkfs`、`dd if=`、Fork 炸弹及 `.env`/`id_rsa`/`*.pem`/`*.key` 写入，即使 `--auto-approve` 开启仍生效）与 `secret-redactor`（自动将工具输出中的 `sk-ant-...`、`sk-...`、`ghp_...`、`gho_...`、`AKIA...` 脱敏为 `[REDACTED]`），另提供可选 `console-tracer`（`--trace-events`）。
> - **CLI 与 REPL 扩展观测增强**：新增 `--hooks <file>`、`--trace-events`、`--no-default-plugins` 参数与 `/plugins`、`/events [n]` 交互命令，同时完整保留 Stage 4 的官方 SDK、会话持久化、上下文压缩、Token 预算与 JSONL 审计能力。

## 分支演进路径

可按学习顺序切换各阶段分支对照阅读（`main` 持续跟踪最新生产主线）：

`stage-1-basic-loop` → `stage-2-multi-protocol` → `stage-3-tools-approval` → `stage-4-session-context` → `stage-5-events-hooks`

| 分支 | 关注重点 | 核心新增能力 |
| --- | --- | --- |
| `stage-1-basic-loop` | Stage 1 · Mini Agent 起步：单轮单协议 Agent Loop 与基础工具调用 | JDK `HttpClient` + Jackson 极简实现 |
| `stage-2-multi-protocol` | 理解三大协议格式、SSE 逐帧解析、多轮上下文与 HTTP 重试原理 | 手写 OkHttp + `SseReader` + 协议 DTO + `RetryPolicy` |
| `stage-3-tools-approval` | 理解 Coding Agent 文件/Shell 工具、工作目录沙箱与风险分级审批 | `Workspace`、6 工具与 `ToolApprover` |
| `stage-4-session-context` | 官方 SDK 生产化、可观测性与长会话持久化/上下文压缩 | 官方 `openai-java` + `anthropic-java`、`SessionStore`、`ContextCompactor`、`JsonlAuditLogger` |
| **`stage-5-events-hooks`（当前）** | 事件总线、插件扩展体系、前后置 Hook 管道与外部声明式 Shell Hook | `EventBus`、`HookRegistry`、`ShellHookLoader`、`PluginManager`、`SafetyGuardPlugin`、`SecretRedactorPlugin`、`ConsoleTracerPlugin` |

## 核心架构与阅读顺序

1. `events/AgentEvent.java` / `events/EventBus.java`：7 类生命周期事件定义、50 条环形缓冲区、退订句柄与监听器故障隔离。
2. `hooks/HookDecision.java` / `hooks/HookRegistry.java` / `hooks/ShellHookLoader.java`：`sealed interface` 强类型拦截决策、`beforeTool`/`afterTool` 顺序管道与 `.agent/hooks.json` 外部脚本加载器。
3. `plugins/AgentPlugin.java` / `plugins/PluginContext.java` / `plugins/PluginManager.java`：插件注册表与统一工具/Hook/监听器装配，及 `SafetyGuardPlugin`、`SecretRedactorPlugin`、`ConsoleTracerPlugin` 三个内置插件。
4. `Message.java` / `AgentLoop.java` / `Agent.java`：统一消息模型、集成事件总线与 Hook 管道的 `AgentLoop`，以及事务式提交/回滚、自动压缩与自动落盘的 `Agent`。
5. `SessionStore.java` / `ContextCompactor.java` / `OpenAiChatClient.java` / `OpenAiResponsesClient.java` / `AnthropicClient.java`：会话持久化、两级上下文压缩与三协议官方 SDK 封装。
6. `tools/*` / `ToolApprover.java` / `JsonlAuditLogger.java` / `AgentContext.java`：工作目录沙箱工具、风险分级审批、结构化审计、CLI/REPL 与完整 Stage 5 离线演示入口。

## 运行环境要求

- **JDK 25**：项目使用 Java 25（`maven.compiler.release=25`，支持 `IO.println` 等特性），仓库内附 `mise.toml` 方便统一工具链版本（可用 `mise exec -- mvn ...` 执行）。
- **Maven 3.9+**。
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

## 离线演示（无需 API Key）

无参数直接运行，会在系统临时目录内执行完整的 Stage 5 离线演示（自动清理临时目录）：启用 `SafetyGuardPlugin`、`SecretRedactorPlugin` 与 `EventBus` → `read_file` 自动将模拟密钥 `sk-demo-...` 脱敏为 `[REDACTED]` → `safety-guard` 在审批前拦截 `rm -rf /` → 审批写入与拒绝 → 会话持久化落盘与跨实例恢复 → `/compact` 上下文压缩 → 输出 `/plugins` 摘要、完整事件时间线与 JSONL 审计日志：

```sh
mvn -q compile exec:java
```

## Splash 说明

**Splash** 是面向 macOS / Apple Silicon 的本机推理服务，默认监听 `http://127.0.0.1:18354/v1`，并在同一端口同时兼容 **OpenAI Chat Completions**、**OpenAI Responses** 和 **Anthropic Messages** 三种协议。因此本仓库将 Splash 设为 `--local` 模式的默认预设（地址 `http://127.0.0.1:18354/v1`，模型 `local/qwen4`，占位密钥 `"local"`），方便在单台开发机上零配置体验三种协议。

使用本机 Splash 时，先通过 `splash status` 确认服务状态（未启动时运行 `splash qwen4`）：

```sh
# 任选一条，进入交互式流式对话（默认启用 safety-guard 与 secret-redactor）
mvn -q compile exec:java -Dexec.args="--local chat"
mvn -q compile exec:java -Dexec.args="--local responses"
mvn -q compile exec:java -Dexec.args="--local anthropic"

# 开启实时事件追踪并加载自定义外部 Shell Hook 配置
mvn -q compile exec:java -Dexec.args="--local chat --trace-events --hooks .agent/hooks.json --session work-01"

# 禁用内置默认插件（仅用于调试对照）
mvn -q compile exec:java -Dexec.args="--local chat --no-default-plugins"
```

## CLI 参数与 REPL 命令

### 新增 Stage 5 CLI 参数（兼容全部 Stage 4 参数）

| 参数 | 说明 | 默认值 |
| --- | --- | --- |
| `--hooks <file>` | 显式加载外部 Shell Hook 配置文件（未指定时自动探测 `<workspaceRoot>/.agent/hooks.json`） | 自动探测 `.agent/hooks.json` |
| `--trace-events` | 启用内置 `console-tracer` 插件，将实时生命周期事件输出到 `stderr` | `false` |
| `--no-default-plugins` | 禁用默认内置的 `safety-guard` 与 `secret-redactor` 插件 | `false` |
| `--session <id>` | 指定会话 ID（磁盘存在则自动恢复，不存在则新建） | 自动生成 |
| `--session-dir <dir>` | 指定会话 JSON 存储目录 | `<workspaceRoot>/.agent/sessions` |
| `--resume` | 恢复 `--session-dir` 中最近一次更新的会话 | `false` |
| `--max-context-tokens <n>` | 上下文窗口 Token 预算上限（达 75% 且轮次 > 2 自动压缩） | `32000` |

### REPL 交互命令

- `/plugins`：查看已加载插件、已注册工具（含自定义插件工具）、`before_tool`/`after_tool` Hook 数量与事件监听器数量。
- `/events [n]`：打印最近记录的生命周期事件时间线（默认最多 50 条，可指定条数如 `/events 10`）。
- `/usage`：打印当前会话 ID、累计请求数/Token/耗时，以及当前上下文预算估算。
- `/compact`：立即手动触发上下文压缩，打印压缩前后的消息条数与估算 Token 变化。
- `/sessions`：按最近更新时间倒序列出已保存会话（`*` 标出当前活动会话）。
- `/save`：立即将当前会话快照原子保存到磁盘并输出文件路径。
- `/load <id>`：从磁盘加载指定会话到当前 `Agent`（自动清空本会话已记住的 `[a]` 工具授权）。
- `/reset`：清空对话历史、用量统计、压缩计数与本会话记住的工具授权。
- `/exit`（或 EOF）：退出程序。

## 外部声明式 Shell Hook（`.agent/hooks.json`）

在工作目录放置 `.agent/hooks.json`（或通过 `--hooks <file>` 指定）即可用任意脚本语言扩展工具拦截与输出转换规则：

```json
{
  "before_tool": [
    {
      "matcher": "shell",
      "command": "payload=$(cat); echo \"$payload\" | grep -q 'git push --force' && { echo '禁止 force push' >&2; exit 2; } || exit 0",
      "timeout_seconds": 5
    }
  ],
  "after_tool": [
    {
      "matcher": "*",
      "command": "cat >/dev/null",
      "timeout_seconds": 5
    }
  ]
}
```

协议约定：
- **stdin**：JSON 对象，包含 `event`（`before_tool` / `after_tool`）、`session_id`、`step`、`tool_name`、`risk`、`args`（`after_tool` 额外包含 `output`、`error`、`duration_ms`）。
- **退出码**：
  - `0`：放行；`before_tool` 若 stdout 输出 `{"decision":"block","reason":"..."}` 则拦截；`after_tool` 若 stdout 输出 `{"output":"..."}` 则替换工具输出。
  - `2`：`before_tool` 直接拦截，以 stderr（若空则取 stdout）作为拦截原因。
  - 其他非零退出码或超时：自动 **fail-open**，避免外部脚本故障导致 Agent 不可用。

## 编写自定义 Java 插件

实现 `AgentPlugin` 接口并通过 `PluginManager` 或 `agent.registerPlugin(...)` 注册，插件新增的工具会自动透传给 `LlmClient` 并由 `AgentLoop` 调度执行：

```java
AgentPlugin wordCountPlugin = new AgentPlugin() {
    @Override public String name() { return "word-counter"; }
    @Override public String description() { return "注册自定义词数统计工具并监听生命周期事件"; }

    @Override
    public void register(PluginContext ctx) {
        ctx.registerTool(myCustomTool);
        ctx.addBeforeToolHook(hookCtx -> HookDecision.allow());
        ctx.addAfterToolHook(afterCtx -> afterCtx.output());
        ctx.onEvent(event -> IO.println("[custom] " + event.format()));
    }
};

var pluginManager = new PluginManager(DefaultTools.create(Path.of(".")));
pluginManager.register(new SafetyGuardPlugin());
pluginManager.register(new SecretRedactorPlugin());
pluginManager.register(wordCountPlugin);

var agent = new Agent(
        client, pluginManager, approver, audit,
        new ContextCompactor(32_000), store, "my-session", "chat", "local/qwen4");
```

## 自行替换本地模型与云端服务

- **本地模型（`--local`）优先级**：CLI 参数（`--base-url`、`--model`）> 环境变量（`LOCAL_BASE_URL`、`LOCAL_MODEL`、`LOCAL_API_KEY`）> Splash 默认值（`http://127.0.0.1:18354/v1`、`local/qwen4`、`"local"`），严格隔离云端密钥。
- **云端服务**：不带 `--local` 时通过 `AGENT_PROTOCOL`（`chat` / `responses` / `anthropic`）与对应环境变量 `OPENAI_API_KEY` / `OPENAI_MODEL` 或 `ANTHROPIC_API_KEY` / `ANTHROPIC_MODEL` 启动。

```sh
# Ollama + 实时事件追踪
mvn -q compile exec:java -Dexec.args="--local chat --trace-events --base-url http://127.0.0.1:11434/v1 --model qwen2.5:14b"

# 云端 Anthropic + 自定义 hooks.json
AGENT_PROTOCOL=anthropic mvn -q compile exec:java -Dexec.args="--interactive --session claude-work --hooks .agent/hooks.json"
```

## 测试

```sh
mvn test                         # 单元测试 + 本机回环 HTTP 驱动的真实 SDK 集成测试，无需 API Key
mvn -q compile exec:java         # Stage 5 离线演示（插件 + 脱敏 + 安全护栏 + 审批 + 会话 + 压缩 + 事件时间线）
mvn test -Dsplash=true           # 额外运行三种协议的真实本地模型集成测试（支持 LOCAL_BASE_URL / LOCAL_MODEL）
```

测试类说明：
- `EventBusAndHooksTest`：验证 `EventBus` 有序分发/环形缓冲区/退订/异常隔离、7 类生命周期事件完整链路、`BeforeToolHook` 参数改写与审批前拦截（含 `BLOCKED_BY_HOOK` 审计）、`AfterToolHook` 输出转换、外部 Shell Hook（exit 2 / JSON block / exit 0 / fail-open / after_tool 替换 / `*` 匹配 / `.agent/hooks.json` 自动加载）及 Stage 5 CLI 参数解析。
- `PluginTest`：验证自定义插件新增 `AgentTool` + Hook + 事件监听并透传给 `LlmClient`/`AgentLoop`、`SafetyGuardPlugin`（含 `--auto-approve` 下拦截危险命令与 `.env`/`id_rsa`/`*.pem`/`*.key` 而放行安全命令与 `.env.example`）、`SecretRedactorPlugin` 脱敏及 `ConsoleTracerPlugin` 输出。
- `SessionStoreTest`、`ContextCompactorTest`、`LocalConfigTest`、`SdkClientsIntegrationTest`、`ObservabilityTest`、`ToolsTest`、`ApprovalTest`、`AgentLoopTest`：全部 Stage 1–4 核心回归测试。
