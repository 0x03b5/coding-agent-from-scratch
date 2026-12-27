# coding-agent-from-scratch

从零手写到生产级 Coding Agent 的**四语言渐进式学习仓库**（**Java、Go、TypeScript、Python**）：从第一阶段的极简 Mini Agent 起步，按 Git 分支一步步演进至生产级 Coding Agent。

**当前分支：`stage-5-events-hooks` / `main`（第五阶段：事件总线、插件机制与 Hook 拦截管线）**

## 分支学习路径（由浅入深）

仓库按演进阶段划分冻结里程碑分支，`main` 持续跟踪最新生产演进主线（官方 SDK + 自研核心，零 Spring AI / LangChain 等重型框架），建议按顺序切换阅读：

1. **`stage-1-basic-loop`**（**Stage 1 · Mini Agent 起步**）：零 AI 框架、零厂商 SDK，单轮提问、单一非流式协议（Anthropic Messages）、单一受控只读工具，几十行代码看穿最小 Agent Loop 核心闭环。
2. **`stage-2-multi-protocol`**：零 AI 框架、零厂商 SDK，纯手写 HTTP + JSON + SSE，掌握三种主流协议适配、多轮对话回滚与流式工具调用。
3. **`stage-3-tools-approval`**：仍保持零 SDK，新增真实编码工具（`read_file` / `write_file` / `edit_file` / `shell` / `list_files` / `runtime_version`）、工作目录沙箱边界与交互式权限审批机制。
4. **`stage-4-session-context`**：改用各语言官方 OpenAI / Anthropic SDK（补齐重试、超时、本地模型配置化、`/usage` 用量统计与 JSONL 工具审计日志），并新增 Session 磁盘持久化（保存/恢复/列举）、按轮次边界安全的上下文压缩（自动 + 手动 `/compact`）与上下文 Token 预算监控。
5. **`stage-5-events-hooks` / `main`**（当前分支）：新增类型化生命周期**事件总线（`EventBus`）**、**前置/后置 Hook 拦截管线（代码级 + 声明式 `.agent/hooks.json` 外部脚本 Hook）** 与 **插件机制（`PluginManager` + 内置安全防护与密钥脱敏插件）**，让 Agent 具备接近真实 Coding Agent 的可扩展架构。

## 与上一阶段（`stage-4-session-context`）的区别与强化点

在第四阶段解决长会话持久化与上下文压缩之后，本分支重点解决生产级 Agent 的**可观测解耦、安全护栏拦截与无侵入扩展**问题：

- **生命周期事件总线（`EventBus`）**：
  - 统一发布 7 类标准事件：`turn_start`、`llm_request`、`llm_response`、`tool_before`、`tool_after`、`compaction`、`turn_end`。
  - 支持多订阅者顺序触发、取消订阅、最近 50 条环形缓冲（供 `/events` 查看）以及**监听器异常隔离**（单个订阅者报错绝不中断主循环）。
- **前置 / 后置 Hook 拦截管线（`HookRegistry` + 外部 Shell Hook）**：
  - `before_tool`：在审批与执行之前介入，可改写参数或直接拦截（`BLOCK`）；被拦截工具不会触发审批与副作用，审计记录为 `blocked_by_hook`，并将拦截原因作为错误结果回填给模型优雅续跑。
  - `after_tool`：在工具结果返回给模型前进行检查、脱敏或改写。
  - **声明式外部脚本 Hook（`.agent/hooks.json` / `--hooks <file>`）**：按 `matcher`（精确工具名或 `*`）匹配，通过 `stdin` 传入 JSON 载荷，约定退出码 `0` 放行（支持 stdout JSON 改写/拦截）、退出码 `2` 显式拦截、其他错误或超时安全降级（fail-open）。
- **插件机制（`PluginManager`）与内置默认插件**：
  - 一个插件可通过 `PluginContext` 一次性注册**自定义工具**（自动下发给三种模型协议）、**事件监听器**和 **Hook**。
  - 默认内置两个实用安全插件（可用 `--no-default-plugins` 关闭）：
    - `safety-guard`：在审批之前直接拦截危险 Shell 命令（如 `rm -rf /`、`mkfs`、`dd if=`、fork 炸弹）及敏感凭证文件写入（`.env`、`id_rsa`、`*.pem`、`*.key`，允许 `.env.example`），即便开启 `--auto-approve` 依然生效。
    - `secret-redactor`：在工具输出进入上下文前自动将 `sk-...`、`sk-ant-...`、`ghp_...`、`gho_...`、`AKIA...` 等密钥脱敏为 `[REDACTED]`。
  - 可选内置 `console-tracer`（通过 `--trace-events` 开启），实时向 `stderr` 打印结构化事件流。
- **新增 CLI 参数与 REPL 命令**：新增 `--hooks <file>`、`--trace-events`、`--no-default-plugins` 以及 `/plugins`、`/events` 交互命令；无参离线演示新增密钥脱敏与危险命令拦截演示。

## 核心能力

- **最小 Agent Loop**：完整的「调用模型 → 解析 Tool Call → 风险校验与权限审批 → 沙箱内执行工具 → 按调用 ID 回填结果 → 再次推理」闭环（单轮最多 12 次模型调用，防止死循环）。
- **三种主流模型协议**：同一份内部消息历史与工具定义，统一适配：
  - OpenAI Chat Completions（`/v1/chat/completions`）
  - OpenAI Responses（`/v1/responses`）
  - Anthropic Messages（`/v1/messages`）
- **流式与非流式输出**：支持普通 JSON 响应与 SSE 流式响应；文本增量到达即输出，分片到达的工具调用参数在完整响应结束后再统一组装执行。
- **多轮连续对话与失败回滚**：进程内维护会话历史；单轮请求异常或断流时不提交半截上下文，支持 `/reset` 清空会话与 `/exit` 退出。
- **离线可运行、可测试**：所有模块均内置不依赖外部 API Key 的离线演示模式与单元测试（含本地回环 HTTP 测试）。
- **文件与 Shell 工具 + 权限审批**：统一提供 `runtime_version`、`list_files`、`read_file`、`write_file`、`edit_file`、`shell` 六个工具；只读工具自动放行，写入与命令执行工具需经交互审批（`[y]/[a]/[n]`）且受工作目录沙箱与超时/输出截断约束。

## 语言模块总览

四个模块彼此独立、CLI 参数风格统一，方便逐行对照不同语言的表达方式：

| 模块 | 语言与运行环境 | 官方 SDK 依赖 | 特点 | 详细说明 |
| --- | --- | --- | --- | --- |
| [`java-agent`](./java-agent) | Java 25 + Maven | `openai-java`、`anthropic-java`、Jackson | 强类型官方 SDK 客户端、Java 25 `sealed interface` / `record`、完整可观测性与审计 | [README](./java-agent/README.md) |
| [`go-agent`](./go-agent) | Go 1.22+ | `openai-go/v3`、`anthropic-sdk-go` | SDK 内置流式累加器与重试、显式 `error` 分类、结构清晰 | [README](./go-agent/README.md) |
| [`ts-agent`](./ts-agent) | TypeScript（Node.js 24+） | `openai`、`@anthropic-ai/sdk` | Node 24 直接运行 `.ts`，基于官方 SDK 异步流与严格类型检查 | [README](./ts-agent/README.md) |
| [`python-agent`](./python-agent) | Python 3.10+ | `openai`、`anthropic` | 显式 `__init__` 直白结构、`pyproject.toml` / `requirements.txt` 依赖管理 | [README](./python-agent/README.md) |

## 工作原理

```text
用户输入（外层 REPL / 多轮会话 history）
   │
   ▼
┌────────────────────────────────────────────────┐
│  Agent Loop（单次提问内部循环，最多 12 步）        │
│                                                │
│  1. 通过官方 SDK 将统一历史转换为对应协议请求      │
│  2. 发送请求（普通响应或流式输出）并记录用量与耗时 │
│  3. 解析模型回复为统一 AssistantMessage          │
│     ├─ 无 tool_calls ──▶ 结束本轮，提交历史      │
│     └─ 有 tool_calls ──▶ 风险校验与权限审批      │
│                          沙箱内执行工具并记审计  │
│                          按 call_id 回填后继续   │
└────────────────────────────────────────────────┘
```

### 三种协议字段对照

所有模块在客户端层把三种线上格式统一归一化为内部的 `AssistantMessage` 与工具结果，从而复用同一套 Agent Loop：

| 维度 | OpenAI Chat Completions | OpenAI Responses | Anthropic Messages |
| --- | --- | --- | --- |
| 默认路径 | `/v1/chat/completions` | `/v1/responses` | `/v1/messages` |
| 系统提示词 | `messages` 中的 `system` | `instructions` | 顶层 `system` |
| 工具调用 | `tool_calls` | `function_call` | `tool_use` |
| 工具结果 | `role: tool`（`tool_call_id`） | `function_call_output`（`call_id`） | `tool_result`（`tool_use_id`） |
| 文本增量 | `delta.content` | `response.output_text.delta` | `text_delta` |
| 流结束标识 | `[DONE]` | `response.completed` | `message_stop` |

## 快速开始

### 1. 离线演示（无需 API Key 或本地模型）

直接不带参数运行，即可用模拟模型跑通完整 Agent Loop 并真实执行本地只读工具：

```sh
# Java
cd java-agent && mvn -q compile exec:java

# Go
cd go-agent && go run .

# TypeScript (Node.js 24+，首次运行需 npm ci)
cd ts-agent && npm ci && node main.ts

# Python（首次运行需安装官方 SDK）
cd python-agent && python3 -m venv .venv && .venv/bin/pip install -r requirements.txt && .venv/bin/python main.py
```

### 2. 接入云端或兼容协议模型服务

不加 `--local` 时，通过环境变量选择协议、地址、模型和密钥（密钥仅从环境变量读取，切勿写入代码）：

| `AGENT_PROTOCOL` | 接口地址配置 | 必填环境变量 |
| --- | --- | --- |
| `chat` | `OPENAI_BASE_URL` 后拼接 `/chat/completions`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| `responses` | `OPENAI_BASE_URL` 后拼接 `/responses`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| `anthropic`（默认） | `ANTHROPIC_MESSAGES_URL` 完整地址（默认 `https://api.anthropic.com/v1/messages`） | `ANTHROPIC_MODEL`、`ANTHROPIC_API_KEY` |

启动交互式对话或单次提问示例：

```sh
# 以 Go 模块为例，其他模块参数一致
cd go-agent
AGENT_PROTOCOL=chat OPENAI_MODEL=gpt-4o-mini OPENAI_API_KEY=sk-... go run . --interactive
AGENT_PROTOCOL=anthropic ANTHROPIC_MODEL=claude-sonnet-4-20250514 ANTHROPIC_API_KEY=sk-ant-... go run . "查询当前运行时版本"
```

### 3. 本地模型联调（`--local`、Splash 与自定义本地服务）

#### 什么是 Splash？

本仓库 `--local` 模式的默认本地预设面向 **Splash**（Apple Silicon / macOS 本机轻量级大模型推理服务）。Splash 默认监听 `http://127.0.0.1:18354/v1`，**单个本地进程即可同时兼容 OpenAI Chat Completions、OpenAI Responses 和 Anthropic Messages 三种协议**，无需申请云端 API Key 就能一次联调全部三套协议，因此被设为默认本地配置。

如果你没有安装 Splash，也完全可以通过 **CLI 参数** 或 **环境变量** 将 `--local` 指向任意本地兼容服务（如 **Ollama**、**LM Studio**、**vLLM**、**llama.cpp** 等）。

#### 本地配置优先级

> **CLI 参数（`--base-url` / `--model`） > 环境变量（`LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY`） > 默认值**

| 配置项 | CLI 参数 | 环境变量 | 默认值（Splash 预设） |
| --- | --- | --- | --- |
| 本地接口基地址 | `--base-url <url>` | `LOCAL_BASE_URL` | `http://127.0.0.1:18354/v1`（Anthropic 自动归一化为基地址并请求 `/v1/messages`） |
| 本地模型名 | `--model <id>` | `LOCAL_MODEL` | `local/qwen4` |
| 本地密钥（可选） | — | `LOCAL_API_KEY` | `local`（`--local` 模式下绝不读取云端 `OPENAI_API_KEY` / `ANTHROPIC_API_KEY`） |

#### 常见本地推理服务切换示例

```sh
# 1. 默认 Splash（无需额外参数，任选 chat / responses / anthropic）
cd java-agent   && mvn -q compile exec:java -Dexec.args="--local chat"
cd go-agent     && go run . --local chat
cd ts-agent     && node main.ts --local chat
cd python-agent && .venv/bin/python main.py --local chat

# 2. 使用 Ollama（通过 CLI 参数覆盖）
cd go-agent && go run . --local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5:7b

# 3. 使用 LM Studio / vLLM（通过环境变量覆盖，四个语言模块通用）
export LOCAL_BASE_URL="http://127.0.0.1:1234/v1"
export LOCAL_MODEL="qwen2.5-coder-7b-instruct"
cd ts-agent && node main.ts --local chat
```

> 注：Ollama / LM Studio / vLLM 等服务通常优先支持 OpenAI Chat Completions（`--local chat`）；仅在你的本地网关实现了对应端点时再使用 `responses` 或 `anthropic`。运行本地集成测试（`SPLASH_TEST=1` / `-Dsplash=true`）同样会读取 `LOCAL_BASE_URL` 与 `LOCAL_MODEL`。

常用参数与交互命令：

- `--hooks <文件>`：加载外部声明式 Shell Hook 配置 JSON（未指定时若 `<workspace>/.agent/hooks.json` 存在则自动加载）
- `--trace-events`：启用内置 `console-tracer` 插件，实时向 `stderr` 输出生命周期事件
- `--no-default-plugins`：禁用内置默认插件（`safety-guard` 与 `secret-redactor`）
- `--session <id>`：指定会话 ID（若已存在则自动恢复历史与用量统计，否则新建）
- `--session-dir <dir>`：指定会话存储目录（默认为 `<workspace>/.agent/sessions`）
- `--resume`：自动恢复 `--session-dir` 中最近更新的会话
- `--max-context-tokens <n>`：上下文 Token 预算上限（默认 `32000`，达到 75% 自动触发压缩）
- `--base-url <url>`：覆盖模型服务基地址（在 `--local` 与云端模式下均生效）
- `--model <id>`：覆盖模型 ID（在 `--local` 与云端模式下均生效）
- `--workspace <dir>`：指定工具允许访问的工作目录根路径（默认为当前目录 `.`）
- `--auto-approve`：自动允许所有写入与命令执行工具（仅建议用于受控脚本/演示环境）
- `--timeout <秒>`：单次模型请求超时时间（默认 `120` 秒）
- `--max-retries <次数>`：SDK 可恢复错误最大重试次数（默认 `3` 次）
- `--audit-log <文件路径>`：将每次工具调用与审批决策以 JSONL 格式追加写入审计日志
- `--no-stream`：关闭 SSE 流式输出，改用普通 JSON 响应
- `--interactive`：带初始问题启动并在回答后继续多轮交互
- `/plugins`：查看已加载插件、已注册工具（内置 + 插件扩展）、Hook 与事件监听器数量
- `/events`：查看当前会话最近记录的生命周期事件（最多 20 条）
- `/sessions`：列出已保存的本地会话
- `/save`：立即保存当前会话到磁盘
- `/load <id>`：加载指定的历史会话（并重置本会话已记住的工具授权）
- `/compact`：手动压缩较早轮次的对话上下文
- `/usage`：查看当前会话 ID、累计请求/Token/耗时、上下文估算占比与压缩次数
- `/reset`：清空当前进程内的会话历史、Token 统计与本会话已记住的工具授权
- `/exit`（或 EOF）：退出交互对话

> **运行平台提示**：`java-agent` 需要 **JDK 25**，`ts-agent` 需要 **Node.js 24+**；`shell` 工具默认调用 `sh -c`，面向 macOS / Linux（Windows 建议在 WSL 或 Git Bash 下运行）。

## 运行测试

每个模块都包含不依赖外部模型的单元测试（覆盖 Agent Loop、工具调用、错误处理、SSE 分片组装与本地回环 HTTP 协议转换）：

```sh
# Java
cd java-agent && mvn test

# Go
cd go-agent && go test -count=1 ./...

# TypeScript（如需静态类型检查：npm ci && npm run check）
cd ts-agent && node --test *.test.ts

# Python（首次运行需创建虚拟环境并安装官方 SDK）
cd python-agent && python3 -m venv .venv && .venv/bin/pip install -r requirements.txt && .venv/bin/python -m unittest -v
```

如果本机已启动 `--local` 对应的兼容服务，可额外运行真实模型集成测试：

```sh
# Java
cd java-agent && mvn test -Dsplash=true

# Go / TypeScript / Python
cd go-agent     && SPLASH_TEST=1 go test -count=1 ./...
cd ts-agent     && SPLASH_TEST=1 node --test *.test.ts
cd python-agent && SPLASH_TEST=1 .venv/bin/python -m unittest -v
```

## 目录结构

```text
coding-agent-from-scratch/
├── LICENSE                # MIT 开源协议
├── README.md              # 仓库总览与多语言对照说明
├── AGENTS.md              # 项目定位与编码约定
├── java-agent/       # Java 25 + openai-java / anthropic-java 实现
├── go-agent/         # Go 1.22+ + openai-go / anthropic-sdk-go 实现
├── ts-agent/         # TypeScript (Node.js 24+) + openai / @anthropic-ai/sdk 实现
└── python-agent/     # Python 3.10+ + openai / anthropic 实现
```

## 学习与演进路线

- [x] **第一阶段**：最小 Agent Loop、Tool Calling、基础消息历史管理
- [x] **第二阶段**：OpenAI Chat / OpenAI Responses / Anthropic 三种协议、多轮对话、SSE 流式输出与多语言对照实现
- [x] **第三阶段**：`ReadFile` / `WriteFile` / `EditFile` / `Shell` 等工具与权限审批机制
- [x] **第四阶段**：Session 持久化、上下文压缩与 Token 预算监控（`stage-4-session-context`）
- [x] **第五阶段**：事件总线、插件机制与 Hook（当前分支 `stage-5-events-hooks` / `main`）
- [ ] **第六阶段**：MCP、SubAgent 与任务调度
- [ ] **第七阶段**：实现 ACP Server，接入外部 Coding Agent 客户端

## 安全说明

- 请仅将请求发送至你信任的模型端点：提示词、多轮对话历史以及工具返回值（包括文件内容、目录列表与命令输出）都会随请求发送。
- 请始终通过环境变量配置 API Key，不要将密钥写入代码仓库。

## 开源协议

本项目采用 [MIT License](./LICENSE) 开源。
