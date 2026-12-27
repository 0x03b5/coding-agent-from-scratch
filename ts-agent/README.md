# TypeScript · Node.js 24+ Coding Agent

> **当前分支：`main`（指向 `prod-sdk`，接近生产环境：官方 SDK + 可观测性与审计）**
>
> **4 阶段分支演进路线**：`stage-1-basic-loop`（单协议基础循环） → `stage-2-multi-protocol`（手写 HTTP/SSE 多协议） → `stage-3-tools-approval`（文件/Shell 工具、工作区沙箱与权限审批） → `prod-sdk` / `main`（官方 SDK + 可观测性与审计）。
>
> **与上一阶段（`stage-3-tools-approval`）的区别与强化点**：
> - 用官方 `openai` 与 `@anthropic-ai/sdk` TypeScript SDK 替换了手写 `fetch` 与 SSE 生成器分帧解析，同时完整保留 Chat Completions、Responses、Anthropic Messages 三种协议及全部 6 个工作区沙箱工具与审批机制。
> - 接入官方 SDK 内置超时与自动重试机制（`--timeout <seconds>` 默认 120s、`--max-retries <n>` 默认 3），并将 `OpenAI.APIError` / `Anthropic.APIError` 统一格式化为易读错误。
> - 新增生产级可观测性：Token 用量与耗时统计（`Usage` / `SessionUsage` 与交互命令 `/usage`），以及结构化 JSONL 工具审计日志（`AuditEvent` / `--audit-log <file>`）。
> - 支持通过 `--base-url` / `--model` 或 `LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY` 灵活替换本地推理服务与模型，同时保留 Splash 开箱即用默认预设。

独立命令行示例，基于 **Node.js 24+** 原生 TypeScript 执行与官方 `openai` / `@anthropic-ai/sdk` SDK。以下命令都在本模块目录运行。

> **运行环境与平台说明**：
> - 需要 **Node.js 24+**（利用原生 TypeScript 语法剥离直接执行 `.ts` 文件）。
> - `shell` 工具底层通过 `sh -c` 执行命令，原生适用于 **macOS / Linux**；在 **Windows** 上请通过 **WSL** 或 **Git Bash** 运行。

## 与上一阶段（`stage-3-tools-approval`）的区别与强化点

- **官方 SDK 替代手写传输层（`client.ts`）**：
  - `chat`：使用 `OpenAI` 官方 SDK `chat.completions.create`（流式启用 `stream_options: { include_usage: true }` 获取 Token 用量）。
  - `responses`：使用 `OpenAI` 官方 SDK `responses.create`（支持流式与非流式事件）。
  - `anthropic`：使用 `Anthropic` 官方 SDK `messages.create` 与 `messages.stream`（通过 `stream.on('text', ...)` 实时输出并由 `await stream.finalMessage()` 汇总结果）。
  - 删除手写 `events` / `chatStream` / `responsesStream` / `anthropicStream` SSE 分帧代码，减少协议边界维护成本，同时保留本地 Splash 自定义 `baseURL` 联调支持。
- **生产级可靠性与可观测性（`agent.ts` / `main.ts`）**：
  - **超时与重试**：新增 `--timeout <seconds>`（默认 `120`）与 `--max-retries <n>`（默认 `3`），直接注入官方 SDK 客户端构造参数。
  - **Token 用量与延迟追踪**：`Reply` 携带 `usage` 与 `durationMs`，`Agent` 维护 `SessionUsage`（请求数、输入/输出/总计 Token、累计耗时），支持交互命令 `/usage` 查看，`/reset` 时清零。
  - **结构化审计日志**：新增 `AuditEvent` 与 `createJsonlAuditLogger`（CLI 参数 `--audit-log <file>`），每次工具调用（自动放行、审批通过、拒绝或失败）都会以 JSONL 落盘。
  - **统一 SDK 错误提示**：识别 `OpenAI.APIError` 与 `Anthropic.APIError`，输出 HTTP 状态码、错误类型与可读信息并保留 `cause`。
- **完整保留 Stage 3 全部安全边界**：
  - 全部 6 个统一工具（`runtime_version` / `list_files` / `read_file` / `write_file` / `edit_file` / `shell`）、`resolveWorkspacePath` 工作区沙箱、`Approver` 审批流（`[y]/[a]/[n]`）、`MAX_STEPS = 12` 及 `--workspace` / `--auto-approve` 均保持一致。

## 安装依赖与快速开始

本分支引入了官方 `openai` 与 `@anthropic-ai/sdk` 依赖，首次运行前请先安装依赖：

```sh
npm ci
# 或 npm install
```

运行示例：

```sh
# 离线演示：在临时工作区演练只读自动放行、审批写入、拒绝编辑、用量统计与 JSONL 审计，结束后自动清理。
node main.ts

# 本机 Splash 多轮对话，任选一种协议
node main.ts --local chat
node main.ts --local responses
node main.ts --local anthropic

# 指定沙箱工作区、重试/超时参数与 JSONL 审计日志
node main.ts --local chat --workspace ./sandbox --timeout 60 --max-retries 2 --audit-log ./audit.jsonl
node main.ts --local chat --workspace ./sandbox --auto-approve --no-stream "列出目录并读取 README.md"
```

`--local` 默认使用 Splash 预设（`http://127.0.0.1:18354/v1`、`local/qwen4`、密钥 `local`），且与云端密钥（`OPENAI_API_KEY` / `ANTHROPIC_API_KEY`）严格隔离，绝不向本地端点发送云端密钥。交互模式下支持：
- `/usage`：查看当前会话累计请求数、Token 用量与耗时。
- `/reset`：清空对话历史、本会话已授权工具集合与用量统计。
- `/exit` 或 EOF：退出会话。

## Splash 说明

**Splash** 是面向 macOS / Apple Silicon 的本地大模型推理服务，默认监听在 `http://127.0.0.1:18354/v1`。它能够**同时兼容** OpenAI Chat Completions、OpenAI Responses 与 Anthropic Messages 三种协议，因此被选为本仓库 `--local` 模式的默认预设，方便一条命令无痛切换并对比三种协议的行为。

## 自行替换本地模型（Ollama / LM Studio / vLLM / Splash）

无需修改代码，即可将 `--local` 指向任意兼容的本地或局域网推理服务。配置优先级如下：

> **CLI 参数（`--base-url` / `--model`） > 环境变量（`LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY`） > 默认值（Splash：`http://127.0.0.1:18354/v1`、`local/qwen4`、`local`）**

URL 会按协议自动归一化：
- `chat` / `responses`（OpenAI SDK）：兼容带 `/v1` 或裸主机地址（自动补齐 `/v1`）。
- `anthropic`（Anthropic SDK）：自动剥离末尾的 `/v1/messages` 或 `/v1`，避免重复拼接 `/v1/messages`。

### 方式一：命令行参数（`--base-url` / `--model`）

```sh
# Ollama（默认端口 11434）
node main.ts --local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5:14b "列出当前目录文件"

# LM Studio（默认端口 1234）
node main.ts --local chat --base-url http://127.0.0.1:1234/v1 --model qwen2.5-coder-7b-instruct

# vLLM（默认端口 8000）
node main.ts --local chat --base-url http://127.0.0.1:8000/v1 --model Qwen/Qwen2.5-Coder-14B-Instruct

# Splash 自定义模型或端口（三协议均支持）
node main.ts --local anthropic --base-url http://127.0.0.1:18354/v1 --model local/qwen4
```

### 方式二：环境变量（`LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY`）

```sh
# Ollama
LOCAL_BASE_URL=http://127.0.0.1:11434/v1 LOCAL_MODEL=qwen2.5:14b node main.ts --local chat

# LM Studio
LOCAL_BASE_URL=http://127.0.0.1:1234/v1 LOCAL_MODEL=qwen2.5-coder-7b-instruct node main.ts --local chat

# vLLM（如开启了 --api-key 校验，可附带 LOCAL_API_KEY）
LOCAL_BASE_URL=http://127.0.0.1:8000/v1 LOCAL_MODEL=Qwen/Qwen2.5-Coder-14B-Instruct LOCAL_API_KEY=token-abc123 node main.ts --local chat

# Splash（可不设环境变量，或按需覆盖）
LOCAL_BASE_URL=http://127.0.0.1:18354/v1 LOCAL_MODEL=local/qwen4 node main.ts --local responses
```

> 说明：`--local` 模式只读取 `LOCAL_API_KEY`（未设置时默认为 `local`），不会读取 `OPENAI_API_KEY` 或 `ANTHROPIC_API_KEY`；联调测试 `SPLASH_TEST=1 node --test *.test.ts` 同样会遵循 `LOCAL_BASE_URL`、`LOCAL_MODEL` 与 `LOCAL_API_KEY`。

## 从 Java 对照阅读

`main.ts` → `agent.ts` → `tools.ts` → `client.ts`

- **`main.ts`**：命令行入口、参数解析（`--base-url`、`--model`、`--timeout`、`--max-retries`、`--audit-log`）、基于 `node:readline/promises` 的交互式 REPL（含 `/usage`）与审批提示，以及临时目录离线演示。
- **`agent.ts`**：核心 `Agent` 与 `AgentLoop`（`MAX_STEPS = 12`）、`SessionUsage` 统计、`sessionApproved` 会话授权集合与 `createJsonlAuditLogger` 审计记录器。
- **`tools.ts`**：6 个工具的 JSON Schema 与风险分级、`resolveWorkspacePath` 工作区沙箱校验，以及文件与子进程执行实现。
- **`client.ts`**：基于官方 `OpenAI` 与 `Anthropic` SDK 的三协议适配器、`resolveClientConfig` 配置解析与 URL 归一化、超时/重试配置与 `APIError` 统一格式化。

## 工具清单与默认边界

| 工具名 | 风险级别 | 默认策略 | 说明 |
| --- | --- | --- | --- |
| `runtime_version` | `read_only` | 自动放行 | 查询当前 Node.js 版本 |
| `list_files` | `read_only` | 自动放行 | 列出工作区目录最多 50 个非隐藏条目（目录带 `/`） |
| `read_file` | `read_only` | 自动放行 | 按行号读取 UTF-8 文件，支持 `offset`/`limit`，最多 16KB |
| `write_file` | `write` | 需审批 | 在工作区内创建或覆盖 UTF-8 文件（自动建父目录） |
| `edit_file` | `write` | 需审批 | 精确唯一匹配替换（0 处或多处匹配均报错） |
| `shell` | `exec` | 需审批 | 在工作区执行 `sh -c`（macOS/Linux 原生支持，Windows 需 WSL/Git Bash），默认超时 15s（上限 60s），输出截断至 8KB |

## 其他模型服务

省略 `--local` 并提供问题或 `--interactive`。密钥只从环境变量读取；同样可通过 `--base-url` 与 `--model` 临时覆盖环境变量中的端点或模型名。只连接可信服务，提示词、消息历史和工具返回的文件内容会发送至对应端点。

| AGENT_PROTOCOL | 端点环境变量 | 必填环境变量 |
| --- | --- | --- |
| chat | `OPENAI_BASE_URL`（可选，默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| responses | `OPENAI_BASE_URL`（可选，默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| anthropic（默认） | `ANTHROPIC_BASE_URL`（可选，默认 `https://api.anthropic.com`；亦兼容 `ANTHROPIC_MESSAGES_URL`） | `ANTHROPIC_MODEL`、`ANTHROPIC_API_KEY` |

## 测试与检查

```sh
npm run check
node --test *.test.ts
SPLASH_TEST=1 node --test *.test.ts
```

- `npm run check`：执行严格 TypeScript 类型检查（`tsc --noEmit`）。
- `node --test *.test.ts`：无需 API Key，覆盖全部 Stage 3 工具/沙箱/审批测试、用量统计与 JSONL 审计日志、`resolveClientConfig` 配置优先级与 URL 归一化测试，以及基于本地回环 HTTP 服务（`127.0.0.1:0`）对真实官方 OpenAI（Chat & Responses）与 Anthropic SDK 的流式/非流式/工具调用/错误格式化端到端测试。
- `SPLASH_TEST=1 node --test *.test.ts`：额外运行三个协议的本机联调（默认连 Splash，可通过 `LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY` 指向其他兼容服务）。
