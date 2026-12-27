# Java Coding Agent

> **当前分支：`stage-4-session-context`（第四阶段：Session 持久化、上下文压缩与 Token 预算监控）**
>
> **与上一阶段（`prod-sdk` / `main`）的区别与强化点**：
> - **会话持久化（`SessionStore` / `SessionRecord` / `SessionSummary`）**：将多轮对话（含系统提示、用户消息、工具调用与工具结果、`SessionUsage`、压缩次数）以人类可读的 JSON 原子写入 `<sessionDir>/<sessionId>.json`（默认 `<workspaceRoot>/.agent/sessions`）；严格校验 `sessionId`（`^[a-zA-Z0-9._-]{1,64}$` 且禁止 `..`）防止路径穿越；失败或中断的轮次只回滚内存，绝不污染磁盘上的已保存会话；加载/切换会话时自动清空本会话临时工具授权，保障安全边界。
> - **上下文窗口 Token 估算与按轮次安全压缩（`ContextCompactor` / `ContextStats` / `CompactionResult`）**：零依赖确定性估算消息 Token（每条固定开销 + UTF-8 字节数 `(bytes + 2) / 3`），监控当前上下文占预算（默认 `32000` tokens，自动压缩阈值 `75%`）的比例；按 `UserMessage` 划分原子轮次，**绝不拆散 `AssistantMessage(toolCalls)` 与 `ToolResults`**，保留最近 `2` 轮完整原文；优先调用无工具 LLM 生成中文摘要，若主摘要失败或返回空白则自动降级为确定性提取摘要。
> - **CLI 与 REPL 会话管理增强**：新增 `--session <id>`、`--session-dir <dir>`、`--resume`、`--max-context-tokens <n>`；交互模式新增 `/sessions`、`/save`、`/load <id>`、`/compact`，并升级 `/usage` 同步展示当前会话 ID、上下文 Token 预算占比与压缩次数。
> - **完整保留 `prod-sdk` 全部能力**：官方 `openai-java`（5.12.1）与 `anthropic-java`（3.27.0）SDK、6 个工作目录沙箱工具、风险分级审批、`JsonlAuditLogger` 审计日志、以及 `--local` 本地模型自由替换与云端密钥隔离机制保持不变。

## 五阶段分支演进路径

可按学习顺序切换各阶段分支对照阅读（默认 `main` 指向 `prod-sdk`）：

`stage-1-basic-loop` → `stage-2-multi-protocol` → `stage-3-tools-approval` → `prod-sdk`（`main`） → `stage-4-session-context`

| 分支 | 关注重点 | 核心新增能力 |
| --- | --- | --- |
| `stage-1-basic-loop` | 最小 Agent 主循环：单协议多轮对话与工具调用闭环 | 最小化单协议实现 |
| `stage-2-multi-protocol` | 理解三大协议格式、SSE 逐帧解析、多轮上下文与 HTTP 重试原理 | 手写 OkHttp + `SseReader` + 协议 DTO + `RetryPolicy` |
| `stage-3-tools-approval` | 理解 Coding Agent 文件/Shell 工具、工作目录沙箱与风险分级审批 | `Workspace`、6 工具与 `ToolApprover` |
| `prod-sdk` / `main` | 面向生产的官方 SDK 迁移、Token/延迟可观测性与 JSONL 审计日志 | 官方 `openai-java` + `anthropic-java`、`SessionUsage`、`JsonlAuditLogger` |
| **`stage-4-session-context`（当前）** | 长会话工程化：会话持久化、上下文窗口压缩与 Token 预算监控 | `SessionStore`、`SessionRecord`、`ContextCompactor`、`ContextStats`、CLI/REPL 会话命令 |

## 核心架构与阅读顺序

1. `Message.java` / `AgentLoop.java` / `Agent.java`：统一消息模型、最大步数工具循环，以及支持事务式提交/回滚、自动压缩与自动落盘的 `Agent` 会话状态机。
2. `SessionStore.java` / `SessionRecord.java` / `SessionSummary.java`：基于临时文件 + `ATOMIC_MOVE` 的会话 JSON 持久化仓库，磁盘格式省略厂商私有 `Replay` 对象，三协议客户端均能直接从标准化 `Message` 无缝恢复上下文。
3. `ContextCompactor.java` / `ContextStats.java` / `CompactionResult.java`：确定性 Token 估算、轮次边界分组、两级摘要（无工具 LLM 主摘要 + 确定性提取降级摘要）。
4. `OpenAiChatClient.java` / `OpenAiResponsesClient.java` / `AnthropicClient.java` / `SdkSupport.java`：三协议官方 SDK 封装与统一错误分类。
5. `tools/*` / `ToolApprover.java` / `JsonlAuditLogger.java`：工作目录沙箱工具、风险分级审批与结构化审计日志。
6. `AgentContext.java`：CLI 参数解析、REPL 交互命令与完整 Stage 4 离线演示入口。

## 运行环境要求

- **JDK 25**：项目使用 Java 25（`maven.compiler.release=25`，支持 `IO.println` 等特性），仓库内附 `mise.toml` 方便统一工具链版本（可用 `mise exec -- mvn ...` 执行）。
- **Maven 3.9+**。
- **`shell` 工具平台说明**：`shell` 工具在 macOS / Linux 下直接通过 `/bin/sh -c` 执行命令；在 Windows 上建议在 **WSL** 或 **Git Bash** 环境中运行。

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

无参数直接运行，会在系统临时目录内执行完整的 Stage 4 离线演示（自动清理临时目录）：多轮工具调用与审批 → 自动持久化会话 JSON → 创建全新 `Agent` 实例从磁盘恢复 → 执行 `/compact` 压缩较早轮次同时保留最近轮次 → 打印 Token 用量、上下文预算与 JSONL 审计日志：

```sh
mvn -q compile exec:java
```

## Splash 说明

**Splash** 是面向 macOS / Apple Silicon 的本机推理服务，默认监听 `http://127.0.0.1:18354/v1`，并在同一端口同时兼容 **OpenAI Chat Completions**、**OpenAI Responses** 和 **Anthropic Messages** 三种协议。因此本仓库将 Splash 设为 `--local` 模式的默认预设（地址 `http://127.0.0.1:18354/v1`，模型 `local/qwen4`，占位密钥 `"local"`），方便在单台开发机上零配置体验三种协议。

使用本机 Splash 时，先通过 `splash status` 确认服务状态（未启动时运行 `splash qwen4`）：

```sh
# 任选一条，进入交互式流式对话（自动生成 sessionId 并持久化到 .agent/sessions）
mvn -q compile exec:java -Dexec.args="--local chat"
mvn -q compile exec:java -Dexec.args="--local responses"
mvn -q compile exec:java -Dexec.args="--local anthropic"

# 指定会话 ID、自定义会话目录、上下文窗口预算、工作目录沙箱与审计日志
mvn -q compile exec:java -Dexec.args="--local chat --session refactor-auth --session-dir /tmp/sessions --max-context-tokens 16384 --workspace /tmp/demo-ws --audit-log /tmp/audit.jsonl"

# 恢复最近一次更新的会话继续对话
mvn -q compile exec:java -Dexec.args="--local chat --resume"
```

## CLI 参数与 REPL 命令

### 新增 Stage 4 CLI 参数

| 参数 | 说明 | 默认值 |
| --- | --- | --- |
| `--session <id>` | 指定会话 ID：磁盘存在则自动恢复，不存在则以该 ID 新建（仅允许 `[a-zA-Z0-9._-]{1,64}` 且禁止 `..`） | 自动生成（如 `20261227-172000-a1b2`） |
| `--session-dir <dir>` | 指定会话 JSON 存储目录 | `<workspaceRoot>/.agent/sessions` |
| `--resume` | 恢复 `--session-dir` 中最近一次更新的会话（若目录为空则新建会话） | `false` |
| `--max-context-tokens <n>` | 上下文窗口 Token 预算上限（达到 75% 且轮次 > 2 时自动压缩） | `32000` |

### REPL 交互命令

- `/usage`：打印当前会话 ID、累计请求数/Token/耗时，以及当前上下文预算估算（`~X / Y tokens (Z%) | 消息 M 条 | 已压缩 C 次`）。
- `/compact`：立即手动触发上下文压缩，打印压缩前后的消息条数与估算 Token 变化。
- `/sessions`：按最近更新时间倒序列出 `--session-dir` 中的已保存会话（`*` 标出当前活动会话）。
- `/save`：立即将当前会话快照原子保存到磁盘并输出文件路径。
- `/load <id>`：从磁盘加载指定会话到当前 `Agent`（同时自动清空本会话已记住的 `[a]` 工具授权）。
- `/reset`：清空对话历史、用量统计、压缩计数与本会话记住的工具授权。
- `/exit`（或 EOF）：退出程序。

高风险工具调用时的终端审批提示：

```text
需要审批工具调用：[WRITE] write_file
操作摘要：写入文件 notes.txt（18 字节，1 行）
[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n):
```

## 自行替换本地模型（Ollama / LM Studio / vLLM / Splash）

无需安装 Splash——任何兼容 OpenAI 或 Anthropic 协议的本地推理服务都可以直接配合 `--local` 使用。

- **优先级**：**CLI 参数（`--base-url <url>`、`--model <model>`）> 环境变量（`LOCAL_BASE_URL`、`LOCAL_MODEL`、`LOCAL_API_KEY`）> Splash 默认值（`http://127.0.0.1:18354/v1`、`local/qwen4`、`"local"`）**。
- **严格隔离云端密钥**：`--local` 模式**绝不会**读取或发送 `OPENAI_API_KEY` / `ANTHROPIC_API_KEY`；仅在显式设置 `LOCAL_API_KEY` 时发送该值，否则固定使用占位密钥 `"local"`。
- **URL 自动归一化**：传入 `http://127.0.0.1:11434/v1`、`http://127.0.0.1:11434` 或 `.../v1/messages` 均可自动适配。

```sh
# Ollama
mvn -q compile exec:java -Dexec.args="--local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5:14b"

# LM Studio
mvn -q compile exec:java -Dexec.args="--local chat --base-url http://127.0.0.1:1234/v1 --model qwen2.5-coder-14b-instruct"

# vLLM（或配合环境变量 LOCAL_API_KEY）
LOCAL_BASE_URL=http://127.0.0.1:8000/v1 LOCAL_MODEL=Qwen/Qwen2.5-Coder-14B-Instruct LOCAL_API_KEY=token-abc123 \
  mvn -q compile exec:java -Dexec.args="--local chat --resume"
```

## 切换到云端模型服务

不带 `--local` 时，程序通过环境变量（亦可用 CLI `--base-url` / `--model` 覆盖）选择服务：

| AGENT_PROTOCOL | 端点配置 | 模型和凭据 |
| --- | --- | --- |
| `chat` | `--base-url` > `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `--model` > `OPENAI_MODEL`；`OPENAI_API_KEY` |
| `responses` | `--base-url` > `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `--model` > `OPENAI_MODEL`；`OPENAI_API_KEY` |
| `anthropic`（默认） | `--base-url` > `ANTHROPIC_BASE_URL` > `ANTHROPIC_MESSAGES_URL`（默认 `https://api.anthropic.com`） | `--model` > `ANTHROPIC_MODEL`；`ANTHROPIC_API_KEY` |

```sh
AGENT_PROTOCOL=chat mvn -q compile exec:java -Dexec.args="--interactive --resume --workspace . --audit-log audit.jsonl"
AGENT_PROTOCOL=responses mvn -q compile exec:java -Dexec.args="--timeout 90 列出当前目录的文件"
AGENT_PROTOCOL=anthropic mvn -q compile exec:java -Dexec.args="--interactive --session claude-work"
```

## Java 接口示例

```java
var client = new OpenAiChatClient(
        URI.create("http://127.0.0.1:18354/v1"), null, "local/qwen4", Duration.ofSeconds(120), 3);
var tools = DefaultTools.create(Path.of("."));
ToolApprover approver = req -> req.risk() == ToolRisk.WRITE ? ApprovalDecision.ALLOW_ONCE : ApprovalDecision.DENY;
AuditLogger audit = new JsonlAuditLogger(Path.of("audit.jsonl"));
SessionStore store = new SessionStore(Path.of(".agent/sessions"));
ContextCompactor compactor = new ContextCompactor(32_000);

var agent = new Agent(client, tools, approver, audit, compactor, store, "my-session", "chat", "local/qwen4");
agent.loadSession("my-session"); // 存在则恢复历史，不存在则从头开始
agent.send("查看 README.md 前 20 行", IO::print);
IO.println(agent.usage().format());
IO.println(agent.contextStats().format());
CompactionResult compacted = agent.compact();
```

## 测试

```sh
mvn test                         # 单元测试 + 本机回环 HTTP 驱动的真实 SDK 集成测试，无需 API Key
mvn -q compile exec:java         # Stage 4 离线演示（工具 + 审批 + 会话落盘/恢复 + 压缩 + 审计）
mvn test -Dsplash=true           # 额外运行三种协议的真实本地模型集成测试（支持 LOCAL_BASE_URL / LOCAL_MODEL）
```

测试类说明：
- `SessionStoreTest`：验证会话保存/加载/列举/最新查找、跨实例恢复、失败回滚不污染磁盘、切换会话清空授权、`sessionId` 路径穿越防护与 Stage 4 CLI 参数解析。
- `ContextCompactorTest`：验证确定性 Token 估算、预算占比统计、按轮次边界压缩（绝不拆散 `tool_call` 与 `tool_result`）、LLM 主摘要与确定性降级摘要，以及自动/手动压缩。
- `LocalConfigTest`：验证 `--local` / 云端配置的 CLI > 环境变量 > 默认值优先级、云端密钥隔离、`--base-url`/`--model` 解析以及三协议 URL 归一化。
- `SdkClientsIntegrationTest`：使用本机回环 `HttpServer` 真实驱动官方 `openai-java` 和 `anthropic-java`（流式 + 非流式 + 工具调用 + Usage + 错误分类 + `--local` 密钥隔离）。
- `ObservabilityTest`：验证 `SessionUsage` 多轮累计、失败回滚与 `reset()` 清零，以及 `JsonlAuditLogger` 输出合法 JSONL 记录。
- `ToolsTest`、`ApprovalTest`、`AgentLoopTest`：覆盖 6 个内置工具、`Workspace` 沙箱拦截、权限审批与 `MAX_STEPS = 12`。
