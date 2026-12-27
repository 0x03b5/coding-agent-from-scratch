# Java Coding Agent

> **当前分支：`main`（指向 `prod-sdk`：接近生产环境的官方 SDK + 可观测性与审计）**
>
> **与上一阶段（`stage-3-tools-approval`）的区别与强化点**：
> - **切换到官方厂商 Java SDK**：使用 `com.openai:openai-java`（5.12.1）和 `com.anthropic:anthropic-java`（3.27.0）替代全部手写 HTTP/SSE/重试/协议线格式代码——移除了 `HttpLlmClient`、`SseReader`、`RetryPolicy`、3 套 `StreamAccumulator` 以及 `dto/ChatCompletions`、`dto/Responses`、`dto/AnthropicMessages`、`dto/StreamEvent` 等 11 个底层协议样板文件。
> - **内置超时、重试与错误分类**：三种协议客户端（`OpenAiChatClient`、`OpenAiResponsesClient`、`AnthropicClient`）直接复用官方 SDK 的超时、指数退避重试与流式累加器（`ChatCompletionAccumulator`、`MessageAccumulator`），支持 CLI `--timeout <seconds>`（默认 120s）与 `--max-retries <n>`（默认 3），并对 401/403、429 限流、超时、网络中断和服务端错误提供统一友好错误提示。
> - **Token 用量与延迟统计**：新增 `Usage`、`SessionUsage`，在 `AssistantMessage` 上携带用量与耗时，流式 Chat 自动启用 `stream_options.include_usage=true`；交互模式新增 `/usage` 查看本会话请求数、输入/输出/总 Token 与累计耗时（`/reset` 同步清零）。
> - **结构化工具审计日志**：新增 `AuditEvent`、`AuditLogger`、`JsonlAuditLogger`，每次工具调用（无论只读放行、审批通过、执行失败还是用户拒绝）均记录时间戳、风险级别、审批决策、耗时与结果状态；CLI 新增 `--audit-log <file>` 追加写入 JSONL。
> - **本地模型可自由替换**：`--local` 模式默认对接 Splash（`http://127.0.0.1:18354/v1` / `local/qwen4`），同时支持通过 `--base-url` / `--model` 或 `LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY` 一键切换 Ollama、LM Studio、vLLM 等任意本地推理服务，且严格隔离云端 API Key。
> - **完整保留第三阶段安全能力**：6 个统一工具（`runtime_version`、`list_files`、`read_file`、`write_file`、`edit_file`、`shell`）、`Workspace` 沙箱隔离与 `[y]/[a]/[n]` 权限审批机制保持不变。

## 四阶段分支演进路径

默认分支 `main` 指向最终的 `prod-sdk` 分支，可按学习顺序切换各阶段分支对照阅读：

`stage-1-basic-loop` → `stage-2-multi-protocol` → `stage-3-tools-approval` → `prod-sdk`（`main`）

| 分支 | 关注重点 | HTTP / 协议层 |
| --- | --- | --- |
| `stage-1-basic-loop` | 最小 Agent 主循环：单协议多轮对话与工具调用闭环 | 最小化单协议实现 |
| `stage-2-multi-protocol` | 理解三大协议格式、SSE 逐帧解析、多轮上下文与 HTTP 重试原理 | 手写 OkHttp + `SseReader` + 协议 DTO + `RetryPolicy` |
| `stage-3-tools-approval` | 理解 Coding Agent 文件/Shell 工具、工作目录沙箱与风险分级审批 | 延续手写协议层，新增 `Workspace`、6 工具与 `ToolApprover` |
| **`prod-sdk` / `main`（当前）** | 面向生产的官方 SDK 迁移、Token/延迟可观测性与 JSONL 审计日志 | 官方 `openai-java` + `anthropic-java` SDK |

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

无参数直接运行，会在系统临时目录内执行完整 `prod-sdk` 离线演示（自动清理临时目录），展示只读工具自动放行、审批通过的 `write_file`、被拒绝的 `edit_file`、累计 Token 用量统计以及生成的 JSONL 审计日志：

```sh
mvn -q compile exec:java
```

## Splash 说明

**Splash** 是面向 macOS / Apple Silicon 的本机推理服务，默认监听 `http://127.0.0.1:18354/v1`，并在同一端口同时兼容 **OpenAI Chat Completions**、**OpenAI Responses** 和 **Anthropic Messages** 三种协议。因此本仓库将 Splash 设为 `--local` 模式的默认预设（地址 `http://127.0.0.1:18354/v1`，模型 `local/qwen4`，占位密钥 `"local"`），方便在单台开发机上零配置体验三种协议。

使用本机 Splash 时，先通过 `splash status` 确认服务状态（未启动时运行 `splash qwen4`）：

```sh
# 任选一条，进入交互式流式对话（默认连接本机 Splash）
mvn -q compile exec:java -Dexec.args="--local chat"
mvn -q compile exec:java -Dexec.args="--local responses"
mvn -q compile exec:java -Dexec.args="--local anthropic"

# 组合使用工作目录沙箱、JSONL 审计日志、超时与重试参数
mvn -q compile exec:java -Dexec.args="--local chat --workspace /tmp/demo-ws --audit-log /tmp/audit.jsonl --timeout 60 --max-retries 2"

# 在受控环境中跳过交互审批（谨慎使用）
mvn -q compile exec:java -Dexec.args="--local chat --workspace /tmp/demo-ws --auto-approve"
```

## 自行替换本地模型（Ollama / LM Studio / vLLM / Splash）

无需安装 Splash——任何兼容 OpenAI 或 Anthropic 协议的本地推理服务都可以直接配合 `--local` 使用。

### 配置优先级与密钥隔离

- **优先级**：**CLI 参数（`--base-url <url>`、`--model <model>`）> 环境变量（`LOCAL_BASE_URL`、`LOCAL_MODEL`、`LOCAL_API_KEY`）> Splash 默认值（`http://127.0.0.1:18354/v1`、`local/qwen4`、`"local"`）**。
- **严格隔离云端密钥**：`--local` 模式**绝不会**读取或发送 `OPENAI_API_KEY` / `ANTHROPIC_API_KEY`；仅在显式设置 `LOCAL_API_KEY` 时发送该值，否则固定使用占位密钥 `"local"`。
- **URL 自动归一化**：传入 `http://127.0.0.1:11434/v1`、`http://127.0.0.1:11434` 或 `.../v1/messages` 均可自动适配——OpenAI SDK 对齐到 `/v1`，Anthropic SDK 自动去除末尾 `/v1` 或 `/v1/messages` 再由 SDK 拼接 `/v1/messages`。

### 通过 CLI 参数切换

```sh
# Ollama（默认端口 11434）
mvn -q compile exec:java -Dexec.args="--local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5:14b"

# LM Studio（默认端口 1234）
mvn -q compile exec:java -Dexec.args="--local chat --base-url http://127.0.0.1:1234/v1 --model qwen2.5-coder-14b-instruct"

# vLLM（默认端口 8000）
mvn -q compile exec:java -Dexec.args="--local chat --base-url http://127.0.0.1:8000/v1 --model Qwen/Qwen2.5-Coder-14B-Instruct"

# Splash（显式指定其他本地模型）
mvn -q compile exec:java -Dexec.args="--local anthropic --base-url http://127.0.0.1:18354/v1 --model local/qwen4"
```

### 通过环境变量切换

```sh
# Ollama
LOCAL_BASE_URL=http://127.0.0.1:11434/v1 LOCAL_MODEL=qwen2.5:14b \
  mvn -q compile exec:java -Dexec.args="--local chat"

# LM Studio
LOCAL_BASE_URL=http://127.0.0.1:1234/v1 LOCAL_MODEL=qwen2.5-coder-14b-instruct \
  mvn -q compile exec:java -Dexec.args="--local chat"

# vLLM（如本地服务端开启了 --api-key，可通过 LOCAL_API_KEY 传入）
LOCAL_BASE_URL=http://127.0.0.1:8000/v1 LOCAL_MODEL=Qwen/Qwen2.5-Coder-14B-Instruct LOCAL_API_KEY=token-abc123 \
  mvn -q compile exec:java -Dexec.args="--local chat"

# Splash（也可用于覆盖本机集成测试目标）
LOCAL_BASE_URL=http://127.0.0.1:18354/v1 LOCAL_MODEL=local/qwen4 \
  mvn test -Dsplash=true
```

### 交互命令与审批示例

- `/usage`：打印当前会话累计请求数、输入/输出/总 Token 数与总延迟。
- `/reset`：清空对话历史、会话用量统计与本会话记住的工具授权。
- `/exit`（或 EOF）：退出程序。

高风险工具调用时的终端审批提示：

```text
需要审批工具调用：[WRITE] write_file
操作摘要：写入文件 notes.txt（18 字节，1 行）
[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n):
```

## 切换到云端模型服务

不带 `--local` 时，程序通过环境变量（亦可用 CLI `--base-url` / `--model` 覆盖）选择服务：

| AGENT_PROTOCOL | 端点配置 | 模型和凭据 |
| --- | --- | --- |
| `chat` | `--base-url` > `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `--model` > `OPENAI_MODEL`；`OPENAI_API_KEY` |
| `responses` | `--base-url` > `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `--model` > `OPENAI_MODEL`；`OPENAI_API_KEY` |
| `anthropic`（默认） | `--base-url` > `ANTHROPIC_BASE_URL` > `ANTHROPIC_MESSAGES_URL`（默认 `https://api.anthropic.com`） | `--model` > `ANTHROPIC_MODEL`；`ANTHROPIC_API_KEY` |

```sh
AGENT_PROTOCOL=chat mvn -q compile exec:java -Dexec.args="--interactive --workspace . --audit-log audit.jsonl"
AGENT_PROTOCOL=responses mvn -q compile exec:java -Dexec.args="--timeout 90 列出当前目录的文件"
AGENT_PROTOCOL=anthropic mvn -q compile exec:java -Dexec.args="--interactive"
```

## Java 接口示例

```java
var client = new OpenAiChatClient(
        URI.create("http://127.0.0.1:18354/v1"), null, "local/qwen4", Duration.ofSeconds(120), 3);
var tools = DefaultTools.create(Path.of("."));
ToolApprover approver = req -> req.risk() == ToolRisk.WRITE ? ApprovalDecision.ALLOW_ONCE : ApprovalDecision.DENY;
AuditLogger audit = new JsonlAuditLogger(Path.of("audit.jsonl"));

var agent = new Agent(client, tools, approver, audit);
agent.send("查看 README.md 前 20 行", IO::print);
IO.println(agent.usage().format());
agent.reset();
```

## 测试

```sh
mvn test                         # 单元测试 + 本机回环 HTTP 驱动的真实 SDK 集成测试，无需 API Key
mvn -q compile exec:java         # 离线演示（工具 + 审批 + 用量 + JSONL 审计）
mvn test -Dsplash=true           # 额外运行三种协议的真实本地模型集成测试（支持 LOCAL_BASE_URL / LOCAL_MODEL）
```

测试类说明：
- `LocalConfigTest`：验证 `--local` / 云端配置的 CLI > 环境变量 > 默认值优先级、云端密钥隔离、`--base-url`/`--model` 解析以及三协议 URL 归一化。
- `SdkClientsIntegrationTest`：使用本机回环 `HttpServer` 真实驱动官方 `openai-java`（Chat & Responses，流式 + 非流式 + 工具调用 + Usage）和 `anthropic-java`（流式 + 非流式 + 工具调用 + Usage + 认证错误分类 + `--local` 密钥隔离）。
- `ObservabilityTest`：验证 `SessionUsage` 多轮累计、失败回滚与 `reset()` 清零，以及 `JsonlAuditLogger` 输出合法 JSONL 记录。
- `ToolsTest`、`ApprovalTest`、`AgentLoopTest`：覆盖 6 个内置工具、`Workspace` 沙箱拦截、权限审批与 `MAX_STEPS = 12`。
