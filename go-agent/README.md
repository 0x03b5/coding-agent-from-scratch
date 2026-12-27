# Go Coding Agent（`stage-4-session-context` 第四阶段：Session 持久化、上下文压缩与 Token 预算监控）

> **当前分支：`main` / `stage-4-session-context`（第四阶段：官方 SDK + Session 持久化、上下文压缩与 Token 预算监控）**
>
> **与上一阶段（`stage-3-tools-approval`）的区别与强化点**：
> - **官方 SDK 与生产可观测性（`client.go`）**：切换官方 OpenAI (`openai-go/v3`) & Anthropic (`anthropic-sdk-go`) SDK，补齐超时重试、错误分类、`/usage` 统计、JSONL 审计日志与可配置本地/云端模型。
> - **Session 持久化与原子落盘（`session.go`）**：新增 `SessionStore` 与 `SessionRecord`，将会话历史、Token 用量与压缩次数以格式化 JSON 原子写入 `<workspaceRoot>/.agent/sessions/<sessionId>.json`（同目录临时文件 + `os.Rename`，防中途崩溃损坏）；严格校验 `sessionId`（`^[a-zA-Z0-9._-]{1,64}$`，拒绝 `/`、`\`、`..` 与空值）防止路径穿越；支持 `--session <id>`、`--session-dir <dir>`、`--resume` 以及每轮成功后自动保存、失败轮次严格回滚且不覆盖磁盘快照。
> - **上下文窗口 Token 估算与预算监控（`context.go`）**：零依赖确定性估算器 `EstimateTokens(history)`（每条消息固定开销 + ASCII/非 ASCII 字节与字符启发式），通过 `Agent.ContextStats()` 与 `--max-context-tokens <n>`（默认 `32000`）实时监控上下文占用百分比（`/usage` 同步展示会话 ID、Token 统计、预算占比与压缩次数）。
> - **轮次边界安全的两级上下文压缩（`context.go` & `agent.go`）**：按“真实用户文本提问”切分原子轮次（严格排除 Anthropic `tool_result` 与 Responses `function_call_output`，**绝不拆分 `tool_call` 与 `tool_result`**），保留最近 `KeepRecentTurns`（默认 `2`）轮原样，将更早轮次压缩为三协议通用的摘要交替对。优先调用模型生成中文摘要；若摘要调用失败、返回空文本或误调工具，自动退回确定性抽取式兜底摘要，确保压缩永不中断会话。当估算上下文达到 `75%` 预算时自动压缩，也支持 `/compact` 手动触发。
> - **增强 REPL 会话管理（`main.go`）**：新增 `/sessions`、`/save`、`/load <id>`（加载时自动清空 `sessionApproved` 审批缓存确保安全）、`/compact`，并升级 `/usage` 与零密钥离线演示（完整演示多轮工具/审批 → 落盘 → 新建 Agent 恢复 → 压缩 → `/usage` 与审计日志）。
>
> **完整演进路线**：
> 1. `stage-1-basic-loop`：Stage 1 · Mini Agent 起步（单轮单协议 Agent Loop 与只读工具）。
> 2. `stage-2-multi-protocol`：纯标准库手写 HTTP/SSE 多协议客户端与多轮 Agent Loop（看清每一层字节与协议细节）。
> 3. `stage-3-tools-approval`：6 个文件/Shell 工具、工作目录沙箱与 fail-closed 权限审批。
> 4. `stage-4-session-context` / `main`（当前分支）：官方 OpenAI & Anthropic SDK、用量与审计日志、Session 原子持久化/恢复、轮次边界安全的两级上下文压缩与 Token 预算监控。

以下命令均在 `go-agent/` 目录运行。

## 快速开始

```sh
# 离线演示（无需 API Key）：在临时目录完整演示多轮工具审批 -> 落盘保存 -> 新建 Agent 恢复 -> 上下文压缩 -> 用量与审计汇总
go run .

# 本机默认预设（Splash）多轮对话，自动生成 sessionId 并落盘保存
go run . --local chat
go run . --local responses
go run . --local anthropic

# 指定会话 ID、自定义会话目录与上下文预算上限
go run . --local chat --session refactor-auth --session-dir /tmp/agent-sessions --max-context-tokens 16000

# 恢复最近一次会话（或配合 --session <id> 恢复指定会话）
go run . --local chat --resume
go run . --local chat --session refactor-auth --resume

# 生产常用参数组合：沙箱目录 + 持久化会话 + JSONL 审计日志 + 自定义超时与重试
go run . --local chat --workspace /tmp/demo-project --session sprint-1 --audit-log /tmp/agent-audit.jsonl --timeout 60 --max-retries 2 --interactive
```

### 新增 CLI 参数

| 参数 | 说明 | 默认值 |
| --- | --- | --- |
| `--session <id>` | 指定会话 ID（如该 ID 已存在则自动加载继续；否则创建新会话） | 自动生成（如 `20261227-172000-a1b2`） |
| `--session-dir <dir>` | 指定会话 JSON 存储目录 | `<workspaceRoot>/.agent/sessions` |
| `--resume` | 恢复最近更新的会话（与 `--session <id>` 联用时强制恢复指定会话） | 关闭 |
| `--max-context-tokens <n>` | 上下文窗口 Token 预算上限（达 `75%` 时自动触发压缩） | `32000` |

### REPL 交互命令

| 命令 | 说明 |
| --- | --- |
| `/usage` | 查看当前会话 ID、请求数、Token 用量、累计耗时、上下文估算（`~X / Y (Z%)`）与压缩次数 |
| `/compact` | 手动触发上下文压缩，输出压缩前后的消息条数与估算 Token 变化 |
| `/save` | 立即将当前会话原子保存到磁盘并输出文件路径 |
| `/sessions` | 按更新时间倒序展示所有已保存会话（消息数、Token、压缩次数） |
| `/load <id>` | 切换加载另一个已保存会话（自动清空本会话工具审批缓存，确保安全） |
| `/reset` | 清空上下文历史、审批授权、用量统计与压缩计数 |
| `/exit` | 退出多轮对话 |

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

`main.go` → `session.go` → `context.go` → `agent.go` → `tools.go` → `client.go`

- **会话持久化（`session.go`）**：`SessionRecord` 类似 Java 的不可变记录 DTO（`record SessionRecord(...)`），`SessionStore` 对应仓库类，用 `os.CreateTemp` + `Sync` + `os.Rename` 实现原子替换（类似 Java 的 `Files.createTempFile` + `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`）；`ValidateSessionID` 在拼路径前拦截所有非法片段。
- **上下文压缩与估算（`context.go`）**：`EstimateTokens` 用确定性 JSON 字节与字符规则估算 Token；`groupHistoryIntoTurns` 把每轮“真实用户提问 + 工具调用/结果 + 助手回复”打包成不可拆分的切片，保证压缩时不会破坏协议配对关系；`buildExtractiveSummary` 提供永不失败的本地兜底摘要。
- **Agent Loop 与事务提交（`agent.go`）**：`Agent.Send` 在复制切片 `pending` 上完成自动压缩与多步推理，只有本轮成功结束才提交 `a.history`、`a.compactions` 并自动调用 `SaveSession()`；中途报错则完整回滚，不污染内存与磁盘。`LoadSession` / `ApplySession` 在恢复历史时主动清空 `sessionApproved`，避免跨会话继承高风险工具授权。
- **SDK 客户端封装（`client.go`）**：官方 `openai-go/v3` 与 `anthropic-sdk-go` 同时兼容内存态历史、JSON 反序列化恢复后的历史（`[]any` 块列表）以及压缩生成的标准摘要交替对。
- **工具与沙箱（`tools.go`）**：完整保留 6 个统一工具与风险分级：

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

第一条无需真实 API Key：完整覆盖 `SessionStore` 原子持久化/恢复/排序/防路径穿越、失败轮次不损坏磁盘快照、Token 估算与上下文预算监控、三协议轮次边界安全压缩（含 LLM 摘要与确定性兜底）、自动压缩与手动 `/compact`、官方 OpenAI & Anthropic SDK 端到端测试、SDK 错误分类、JSONL 审计日志以及 6 个工具与工作目录沙箱安全边界。第二条额外运行对接本机服务的三协议集成测试（默认对接 Splash，同样支持通过 `LOCAL_BASE_URL` 和 `LOCAL_MODEL` 切换本地模型）。
