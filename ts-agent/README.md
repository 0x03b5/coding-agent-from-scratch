# TypeScript · Node.js 24+ Coding Agent

> **当前分支：`main` / `stage-4-session-context`（第四阶段：官方 SDK + Session 持久化、上下文压缩与 Token 预算监控）**
>
> **分支演进路线**：`stage-1-basic-loop`（Mini Agent 起步） → `stage-2-multi-protocol`（手写 HTTP/SSE 多协议） → `stage-3-tools-approval`（文件/Shell 工具、工作区沙箱与权限审批） → `stage-4-session-context` / `main`（官方 SDK、可观测性/审计、Session 持久化与上下文压缩）。
>
> **与上一阶段（`stage-3-tools-approval`）的区别与强化点**：
> - **官方 SDK 与可观测性**：迁移至官方 `openai` / `@anthropic-ai/sdk` SDK，补齐超时重试、可配置本地模型、`/usage` 统计与 JSONL 工具审计日志。
> - **Session 持久化（`session.ts`）**：新增 `SessionStore` 与 `SessionRecord`（schema `version: 1`），以格式化 JSON 存放在 `<workspaceRoot>/.agent/sessions/<sessionId>.json`（可通过 `--session-dir` 覆盖）；采用同目录临时文件 + 原子 `rename` 落盘、严格 `sessionId` 正则校验防路径遍历；每轮成功后自动保存，失败回合完整回滚且不覆盖磁盘文件。
> - **上下文预算监控与回合安全压缩（`context.ts`）**：内置零依赖确定性估算器 `estimateTokens(history)` 与上下文预算统计（默认 `maxContextTokens = 32000`，`75%` 阈值自动触发压缩，保留最近 `keepRecentTurns = 2` 轮原文）；按真实用户文本消息划分原子回合，跨 `chat` / `responses` / `anthropic` 三种协议绝不拆分 `tool_call` 与 `tool_result`。
> - **两级摘要降级**：优先调用当前模型生成简洁中文摘要，若摘要请求异常、返回空文本或误触发工具调用，自动降级为确定性抽取式摘要，确保压缩永不中断会话。
> - **增强 CLI 与 REPL（`main.ts`）**：新增 `--session <id>`、`--session-dir <dir>`、`--resume`、`--max-context-tokens <n>` 参数，以及 `/sessions`、`/save`、`/load <id>`（切换时清空会话级工具授权）、`/compact` 命令，并升级 `/usage` 展示 `sessionId`、上下文估算占比与压缩次数。

独立命令行示例，基于 **Node.js 24+** 原生 TypeScript 执行与官方 `openai` / `@anthropic-ai/sdk` SDK（零新增第三方依赖）。以下命令都在本模块目录运行。

> **运行环境与平台说明**：
> - 需要 **Node.js 24+**（利用原生 TypeScript 语法剥离直接执行 `.ts` 文件）。
> - `shell` 工具底层通过 `sh -c` 执行命令，原生适用于 **macOS / Linux**；在 **Windows** 上请通过 **WSL** 或 **Git Bash** 运行。

## 与上一阶段（`stage-3-tools-approval`）的区别与强化点

- **Session 持久化与跨实例恢复（`session.ts` / `agent.ts`）**：
  - `SessionStore` 支持 `save(record)`、`load(sessionId)`、`findLatest()` 与按更新时间倒序的 `list()`。
  - 严格校验 `sessionId`（`^[a-zA-Z0-9._-]{1,64}$`，拒绝 `/`、`\`、`..` 与空字符串），默认自动生成可读 ID（如 `20261227-172000-a1b2`）。
  - 每次 `Agent.send()` 仅在整轮成功后提交内存状态并自动原子写盘；若中途出错，历史、用量、压缩计数与磁盘文件均保持回滚不变。
  - 加载/切换会话（`loadSession` / `/load <id>`）会自动清空内存中的 `sessionApproved` 工具授权，防止高风险权限跨会话泄漏。
- **Token 预算监控与回合安全上下文压缩（`context.ts` / `agent.ts`）**：
  - `estimateTokens(history)` 基于每条消息结构开销 + UTF-8 字节数确定性估算上下文占用；`agent.getContextStats()` 返回估算 Token、预算上限、占比百分比与累计压缩次数。
  - `groupTurns(history)` 仅以 `role === 'user' && typeof content === 'string'` 作为新回合起点，避免误切 Anthropic 的 `tool_result` 数组或 Responses 的 `function_call_output`。
  - 压缩时完整保留最近 `keepRecentTurns`（默认 `2`）轮原文，将更早回合压缩为兼容三种协议的 `[历史对话压缩摘要]` user/assistant 对话对；支持阈值自动触发与 `await agent.compact()` / `/compact` 手动触发。
- **官方 SDK 迁移与 Stage 3 完整能力**：
  - 官方 `openai` / `@anthropic-ai/sdk` SDK、Chat/Responses/Anthropic 三协议、可配置本地模型（Splash / Ollama / LM Studio / vLLM）、6 个工作区沙箱工具、审批流（`[y]/[a]/[n]`）、超时重试与 JSONL 审计日志全部保留。

## 安装依赖与快速开始

本分支引入了官方 `openai` 与 `@anthropic-ai/sdk` 依赖，首次运行前请先安装依赖：

```sh
npm ci
# 或 npm install
```

运行示例：

```sh
# 离线演示：多轮工具与审批 -> 会话落盘 -> 新 Agent 实例恢复 -> 手动上下文压缩 -> 输出用量与 JSONL 审计（结束后自动清理）
node main.ts

# 本机 Splash 多轮对话，任选一种协议（自动保存会话到 .agent/sessions）
node main.ts --local chat
node main.ts --local responses
node main.ts --local anthropic

# 指定会话 ID、恢复最新会话、自定义会话目录与上下文 Token 预算
node main.ts --local chat --session sprint-1 --max-context-tokens 16000
node main.ts --local chat --resume --session-dir ./my-sessions

# 指定沙箱工作区、重试/超时参数与 JSONL 审计日志
node main.ts --local chat --workspace ./sandbox --timeout 60 --max-retries 2 --audit-log ./audit.jsonl
node main.ts --local chat --workspace ./sandbox --auto-approve --no-stream "列出目录并读取 README.md"
```

`--local` 默认使用 Splash 预设（`http://127.0.0.1:18354/v1`、`local/qwen4`、密钥 `local`），且与云端密钥（`OPENAI_API_KEY` / `ANTHROPIC_API_KEY`）严格隔离，绝不向本地端点发送云端密钥。交互模式下支持：
- `/usage`：查看当前 `sessionId`、累计请求数、Token 用量、耗时、估算上下文占用（`~X / Y (Z%)`）与压缩次数。
- `/compact`：手动压缩较早回合的上下文，并输出压缩前后的消息数与估算 Token 变化。
- `/save`：立即保存当前会话到磁盘并输出路径。
- `/load <id>`：加载指定历史会话到当前 `Agent`（会自动清空会话级工具授权）。
- `/sessions`：按更新时间倒序列出已保存的会话摘要。
- `/reset`：清空对话历史、本会话已授权工具集合、用量统计与压缩计数。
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

`main.ts` → `agent.ts` → `session.ts` / `context.ts` → `tools.ts` → `client.ts`

- **`main.ts`**：命令行入口、参数解析（新增 `--session`、`--session-dir`、`--resume`、`--max-context-tokens`，保留 `--base-url`、`--model`、`--timeout`、`--max-retries`、`--audit-log`）、交互式 REPL（含 `/usage`、`/compact`、`/save`、`/load`、`/sessions`）与临时目录离线演示。
- **`agent.ts`**：核心 `Agent` 与 `AgentLoop`（`MAX_STEPS = 12`）、事务性回滚提交、自动/手动上下文压缩编排、会话保存/恢复、`SessionUsage` 与 `ContextStats` 统计以及 `createJsonlAuditLogger` 审计记录器。
- **`session.ts`**：`SessionStore` 与 `SessionRecord` 持久化层（相当于 Java 的 `SessionRepository`），负责 `sessionId` 严格校验、原子写盘（临时文件 + `rename`）、`load` / `list` / `findLatest`。
- **`context.ts`**：上下文窗口预算管理与压缩模块（相当于 Java 的 `ContextCompactor`），包含确定性 `estimateTokens`、跨协议回合安全分组 `groupTurns` 以及 LLM + 确定性兜底的两级 `compactHistory`。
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
- `node --test *.test.ts`：无需 API Key，覆盖全部 Stage 3 工具/沙箱/审批测试、用量统计与 JSONL 审计日志、`resolveClientConfig` 配置优先级与 URL 归一化、真实官方 OpenAI（Chat & Responses）与 Anthropic SDK 回环端到端测试，以及 Stage 4 会话持久化、路径遍历拦截、失败回滚、跨协议回合边界压缩与两级摘要降级测试（`session.test.ts`）。
- `SPLASH_TEST=1 node --test *.test.ts`：额外运行三个协议的本机联调（默认连 Splash，可通过 `LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY` 指向其他兼容服务）。
