# Go Coding Agent（`prod-sdk` 生产化官方 SDK 版）

> **当前分支：`main`（默认指向 `prod-sdk`：官方 SDK + 可观测性与审计）**
>
> **与上一阶段（`stage-3-tools-approval`）的区别与强化点**：
> - **官方 Go SDK 替代手写 HTTP/SSE**：删除手写 SSE 解析器 `stream.go`，引入官方 `github.com/openai/openai-go/v3` 与 `github.com/anthropics/anthropic-sdk-go`，统一用官方强类型客户端和流式累加器（`ChatCompletionAccumulator`、Responses 流事件、`anthropic.Message.Accumulate`）实现 Chat Completions / Responses / Anthropic Messages 三种协议。
> - **生产级可靠性（超时、重试与错误分类）**：基于官方 SDK 内置的 `option.WithRequestTimeout`、`option.WithMaxRetries` 与 `context.Context` 实现可配置重试与超时（CLI 新增 `--timeout <sec>` 默认 120s、`--max-retries <n>` 默认 3），并对 `*openai.Error`、`*anthropic.Error` 及上下文超时/取消做友好分类提示。
> - **Token 用量与耗时可观测性**：在 `Reply` 上记录 `Usage` 与 `DurationMs`，在 `Agent` 上累计会话级 `SessionUsage`（支持交互命令 `/usage` 查看，`/reset` 时一并清空）。
> - **结构化工具审计日志（JSONL）**：引入 `AuditEvent` 与 `Agent.AuditLogger`，记录每次工具调用的时间戳、工具名、风险等级、审批决定、耗时、是否出错与摘要；通过 `--audit-log <file>` 可持久化为 JSONL 文件。
> - **完整保留第三阶段安全能力**：6 个统一工具、规范化工作目录沙箱（防 `..` 穿越与符号链接逃逸）、fail-closed 交互审批（`[y]/[a]/[n]`）、`maxSteps = 12` 及零密钥离线演示全部完整保留。
>
> **完整四分支演进路线**：
> 1. `stage-1-basic-loop`：最小教学版单协议 Agent Loop（理解核心循环与工具调用）。
> 2. `stage-2-multi-protocol`：纯标准库手写 HTTP/SSE 多协议客户端与多轮 Agent Loop（看清每一层字节与协议细节）。
> 3. `stage-3-tools-approval`：6 个文件/Shell 工具、工作目录沙箱与 fail-closed 权限审批。
> 4. `prod-sdk`（`main` 默认指向此分支）：切换官方 OpenAI & Anthropic SDK，补齐超时重试、用量统计、错误分类与 JSONL 审计日志。

以下命令均在 `go-agent/` 目录运行。

## 快速开始

```sh
# 离线演示（无需 API Key）：在自动清理的临时目录演示只读放行、写入审批、编辑拒绝、Token 用量与审计记录
go run .

# 本机默认预设（Splash）多轮对话，任选一种协议（自动配置本地地址与占位密钥）
go run . --local chat
go run . --local responses
go run . --local anthropic

# 生产常用参数组合：指定沙箱目录、开启 JSONL 审计日志、自定义超时与重试次数
go run . --local chat --workspace /tmp/demo-project --audit-log /tmp/agent-audit.jsonl --timeout 60 --max-retries 2 --interactive

# 仅在可信沙箱中跳过交互审批
go run . --local chat --workspace /tmp/demo-project --auto-approve --no-stream "请调用 runtime_version 工具查询 Go 版本"
```

交互模式支持 `/usage`（查看会话 Token 与耗时统计）、`/reset`（清空上下文、会话审批授权与用量统计）、`/exit`（退出）。

## Splash 说明

**Splash** 是面向 macOS / Apple Silicon 的本地大模型推理服务，默认监听 `http://127.0.0.1:18354/v1`，并且**同时兼容 OpenAI Chat Completions、OpenAI Responses 与 Anthropic Messages 三种协议**。

因此，本项目的 `--local` 模式默认以 Splash 作为零配置预设：
- 默认地址：`http://127.0.0.1:18354/v1`（选择 `anthropic` 协议时会自动去掉末尾 `/v1`，由 `anthropic-sdk-go` 请求 `/v1/messages`）
- 默认模型：`local/qwen4`
- 默认密钥：占位密钥 `"local"`（`--local` 模式严格隔离云端密钥，**不会**读取 `OPENAI_API_KEY` 或 `ANTHROPIC_API_KEY`）

如果你本机没有运行 Splash，完全可以直接通过下方的 CLI 参数或环境变量切换到 Ollama、LM Studio、vLLM 等任意兼容的本地推理服务，也可以直接运行 `go run .` 体验离线演示。

## 自行替换本地模型

配置优先级为：**CLI 参数（`--base-url`、`--model`） > 环境变量（`LOCAL_BASE_URL`、`LOCAL_MODEL`、`LOCAL_API_KEY`） > 默认值（Splash：`http://127.0.0.1:18354/v1`、`local/qwen4`、`"local"`）**。

地址会自动按协议规范化（例如传入 `http://127.0.0.1:11434/v1` 或 `http://127.0.0.1:11434` 均可正常使用；Anthropic 协议会自动去掉末尾 `/v1` 或 `/v1/messages`）。

### 方式一：通过 CLI 参数指定

```sh
# Ollama（默认端口 11434）
go run . --local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5-coder:7b "列出当前目录文件"

# LM Studio（默认端口 1234）
go run . --local chat --base-url http://127.0.0.1:1234/v1 --model qwen2.5-coder-7b-instruct

# vLLM（默认端口 8000）
go run . --local chat --base-url http://127.0.0.1:8000/v1 --model Qwen/Qwen2.5-Coder-7B-Instruct

# Splash（默认地址，仅替换模型）
go run . --local responses --model local/qwen4
```

也支持 `--base-url=<url>` 与 `--model=<model>` 等号写法。

### 方式二：通过环境变量指定

```sh
# Ollama
LOCAL_BASE_URL=http://127.0.0.1:11434/v1 LOCAL_MODEL=qwen2.5-coder:7b go run . --local chat

# LM Studio
LOCAL_BASE_URL=http://127.0.0.1:1234/v1 LOCAL_MODEL=qwen2.5-coder-7b-instruct go run . --local chat

# vLLM（如本地服务开启了鉴权，可额外设置 LOCAL_API_KEY）
LOCAL_BASE_URL=http://127.0.0.1:8000/v1 LOCAL_MODEL=Qwen/Qwen2.5-Coder-7B-Instruct LOCAL_API_KEY=your-local-token go run . --local chat

# Splash（显式指定或留空使用默认值）
LOCAL_BASE_URL=http://127.0.0.1:18354/v1 LOCAL_MODEL=local/qwen4 go run . --local anthropic
```

## 从 Java 对照阅读

`main.go` → `agent.go` → `tools.go` → `client.go`

- **SDK 客户端封装（`client.go`）**：不再手动拼装 HTTP 请求头和逐行解析 SSE；Chat 流式使用 `openai.ChatCompletionAccumulator`，Anthropic 流式使用 `anthropic.Message.Accumulate`，超时与指数退避重试直接交给官方 SDK 的 `option.WithRequestTimeout` / `option.WithMaxRetries`。错误分类使用 `errors.As(err, &oaErr)` / `errors.As(err, &antErr)`，类似 Java 的 `catch (OpenAiException e)` / `catch (AnthropicException e)`。
- **Agent Loop 与可观测性（`agent.go`）**：`Agent` 在每次模型调用后累加 `SessionUsage`，在每次工具调用（无论允许还是拒绝）后回调 `AuditLogger`。`AuditLogger` 是函数类型 `func(AuditEvent)`，类似 Java 的 `Consumer<AuditEvent>`。
- **工具与沙箱（`tools.go`）**：与 `stage-3-tools-approval` 保持一致的 6 个工具与风险分级：

| 工具名 | 风险等级 | 默认行为 | 说明 |
| --- | --- | --- | --- |
| `runtime_version` | `RiskReadOnly` | 自动放行 | 返回 `runtime.Version()` |
| `list_files` | `RiskReadOnly` | 自动放行 | 列出工作目录内最多 50 个非隐藏条目（目录带 `/`） |
| `read_file` | `RiskReadOnly` | 自动放行 | 按行号读取 UTF-8 文件，支持 `offset`/`limit`，16KB 截断 |
| `write_file` | `RiskWrite` | 需要审批 | 写入 UTF-8 文件（自动建父目录），返回字节/行数 |
| `edit_file` | `RiskWrite` | 需要审批 | 精确替换唯一匹配文本（0 处或多处匹配均报错） |
| `shell` | `RiskExec` | 需要审批 | 在工作目录内通过 `sh -c` 执行命令（macOS/Linux 原生支持；Windows 请在 WSL 或 Git Bash 环境下运行），默认 15s（上限 60s）超时，输出截断 8KB |

## 其他模型服务（云端）

省略 `--local` 并提供问题或 `--interactive`。密钥仅通过环境变量读取，`--base-url` 与 `--model` 同样可覆盖对应的端点和模型环境变量：

| AGENT_PROTOCOL | 端点环境变量（可选，可用 `--base-url` 覆盖） | 模型与密钥环境变量（模型可用 `--model` 覆盖） |
| --- | --- | --- |
| chat | `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| responses | `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| anthropic（默认） | `ANTHROPIC_BASE_URL`（兼容 `ANTHROPIC_MESSAGES_URL`，默认 `https://api.anthropic.com`） | `ANTHROPIC_MODEL`、`ANTHROPIC_API_KEY` |

## 测试

```sh
go test -v -count=1 ./...
SPLASH_TEST=1 go test -v -count=1 ./...
```

第一条无需真实 API Key：通过 `net/http/httptest.NewServer` 端到端验证官方 OpenAI SDK（Chat & Responses 的流式/非流式、工具调用与用量统计）、官方 Anthropic SDK（流式/非流式、工具调用与用量统计）、SDK 错误分类、配置优先级与地址规范化、`SessionUsage` 累计与重置、JSONL 审计日志以及全部 6 个工具与工作目录沙箱安全边界。第二条额外运行对接本机服务的三协议集成测试（默认对接 Splash，同样支持通过 `LOCAL_BASE_URL` 和 `LOCAL_MODEL` 切换本地模型）。
