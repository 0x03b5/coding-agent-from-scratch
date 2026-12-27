# coding-agent-from-scratch

从零手写到生产级 Coding Agent 的**四语言渐进式学习仓库**（**Java、Go、TypeScript、Python**）：从第一阶段的极简 Mini Agent 起步，按 Git 分支一步步演进至生产级 Coding Agent。

**当前分支：`stage-3-tools-approval`（第三阶段：文件 / Shell 工具、工作目录沙箱与权限审批）**

## 分支学习路径（由浅入深）

仓库按演进阶段划分为五个递进分支，建议按顺序切换阅读：

1. **`stage-1-basic-loop`**（**Stage 1 · Mini Agent 起步**）：零 AI 框架、零厂商 SDK，单轮提问、单一非流式协议（Anthropic Messages）、单一受控只读工具，几十行代码看穿最小 Agent Loop 核心闭环。
2. **`stage-2-multi-protocol`**：零 AI 框架、零厂商 SDK，纯手写 HTTP + JSON + SSE，掌握三种主流协议适配、多轮对话回滚与流式工具调用。
3. **`stage-3-tools-approval`**（当前分支）：仍保持零 SDK，新增真实编码工具（`read_file` / `write_file` / `edit_file` / `shell` / `list_files` / `runtime_version`）、工作目录沙箱边界与交互式权限审批机制。
4. **`main` / `prod-sdk`**：在第三阶段能力之上，改用各语言官方 OpenAI / Anthropic SDK 实现，补齐重试、超时、本地模型配置化、Token 用量统计（`/usage`）与结构化 JSONL 工具审计日志（`--audit-log`）。
5. **`stage-4-session-context`**：在官方 SDK 基础上，补齐长会话必备的 Session 磁盘持久化（保存/恢复/列举）、按轮次边界安全的上下文压缩（自动 + 手动 `/compact`）与上下文 Token 预算监控。

## 与上一阶段（`stage-2-multi-protocol`）的区别与强化点

相比第二阶段（仅开放受控只读工具 `command`），本分支的核心演进在于让 Agent 真正具备**读写文件与执行命令的“动手能力”**，同时补齐对应的安全边界：

- **6 个统一工具替代单一只读工具**：四语言模块统一提供 `runtime_version`、`list_files`、`read_file`（行号 + `offset`/`limit` + 16KB 截断）、`write_file`、`edit_file`（要求唯一精确匹配，避免误改）、`shell`（`sh -c`、默认 15s / 上限 60s 超时强杀、8KB 输出截断）。
- **工作目录沙箱边界（`--workspace <dir>`）**：所有文件与 Shell 操作均限制在规范化后的工作目录根路径内，拦截 `..` 路径穿越、越界绝对路径以及符号链接逃逸（含新建文件的祖先目录校验）。
- **分级权限审批机制**：工具按风险分为 `read_only`（自动放行）、`write` 与 `exec`（默认需人工审批）。交互模式支持 `[y]` 允许本次、`[a]` 本会话同类自动允许（`/reset` 后清空）、`[n]` 拒绝（默认安全拒绝）；非交互模式默认 fail-closed，需显式传入 `--auto-approve` 才自动放行。
- **拒绝不中断循环**：用户拒绝某次高风险工具调用时，不执行副作用，并将错误结果回填给模型，让模型优雅调整后续回复。
- **循环上限与离线演示升级**：单轮最多模型调用次数从 8 步提升至 12 步；无参离线演示自动在临时目录中演示「只读自动放行 → `write_file` 审批通过 → `edit_file` 拒绝后优雅收尾」完整链路。

**零 AI 框架，零大模型厂商 SDK。** 所有模块都直接基于基础 HTTP 客户端、JSON 编解码和 SSE 流式解析手写而成，代码简洁、结构透明，适合单步断点调试和跨语言对照阅读。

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

| 模块 | 语言与运行环境 | 运行时外部依赖 | 特点 | 详细说明 |
| --- | --- | --- | --- | --- |
| [`java-agent`](./java-agent) | Java 25 + Maven | OkHttp 5.5.1、Jackson | 工程结构较完整，强类型协议 DTO、Java 25 `sealed interface` 与模式匹配 | [README](./java-agent/README.md) |
| [`go-agent`](./go-agent) | Go 1.22+ | 无（纯标准库） | 结构清晰、单文件职责明确，易于理解流式解析与显式错误处理 | [README](./go-agent/README.md) |
| [`ts-agent`](./ts-agent) | TypeScript（Node.js 24+） | 无（`devDependencies` 仅用于类型检查） | Node 24 直接运行 `.ts`，基于原生 `fetch` 与 `async` 流 | [README](./ts-agent/README.md) |
| [`python-agent`](./python-agent) | Python 3.10+ | 无（纯标准库） | 代码最少、直白易读，使用生成器逐帧解析 SSE | [README](./python-agent/README.md) |

## 工作原理

```text
用户输入（外层 REPL / 多轮会话 history）
   │
   ▼
┌────────────────────────────────────────────────┐
│  Agent Loop（单次提问内部循环，最多 8 步）         │
│                                                │
│  1. 将统一 Message 历史转换为对应协议请求          │
│  2. 发送 HTTP 请求（普通 JSON 或 SSE 流式输出）   │
│  3. 解析模型回复为统一 AssistantMessage          │
│     ├─ 无 tool_calls ──▶ 结束本轮，提交历史      │
│     └─ 有 tool_calls ──▶ 本地执行工具            │
│                          将结果按 call_id 回填   │
│                          继续下一轮模型调用       │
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

# TypeScript (Node.js 24+)
cd ts-agent && node main.ts

# Python
cd python-agent && python3 main.py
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

### 3. 本地模型联调（`--local`）

所有模块都内置 `--local <chat|responses|anthropic>` 预设，默认连接 `http://127.0.0.1:18354/v1`、模型 `local/qwen4`（例如本机通过 Splash 或其他同时提供三种端点的本地推理服务部署）：

```sh
# 进入流式多轮对话（任选一种协议：chat / responses / anthropic）
cd java-agent   && mvn -q compile exec:java -Dexec.args="--local chat"
cd go-agent     && go run . --local chat
cd ts-agent     && node main.ts --local chat
cd python-agent && python3 main.py --local chat
```

常用参数与交互命令：

- `--workspace <dir>`：指定工具允许访问的工作目录根路径（默认为当前目录 `.`）
- `--auto-approve`：自动允许所有写入与命令执行工具（仅建议用于受控脚本/演示环境）
- `--no-stream`：关闭 SSE 流式输出，改用普通 JSON 响应
- `--interactive`：带初始问题启动并在回答后继续多轮交互
- `/reset`：清空当前进程内的会话历史与本会话已记住的工具授权
- `/exit`（或 EOF）：退出交互对话

## 运行测试

每个模块都包含不依赖外部模型的单元测试（覆盖 Agent Loop、工具调用、错误处理、SSE 分片组装与本地回环 HTTP 协议转换）：

```sh
# Java
cd java-agent && mvn test

# Go
cd go-agent && go test -count=1 ./...

# TypeScript（如需静态类型检查：npm ci && npm run check）
cd ts-agent && node --test *.test.ts

# Python
cd python-agent && python3 -m unittest -v
```

如果本机已启动 `--local` 对应的兼容服务，可额外运行真实模型集成测试：

```sh
# Java
cd java-agent && mvn test -Dsplash=true

# Go / TypeScript / Python
cd go-agent     && SPLASH_TEST=1 go test -count=1 ./...
cd ts-agent     && SPLASH_TEST=1 node --test *.test.ts
cd python-agent && SPLASH_TEST=1 python3 -m unittest -v
```

## 目录结构

```text
coding-agent-from-scratch/
├── README.md              # 仓库总览与多语言对照说明
├── AGENTS.md              # 项目定位与编码约定
├── java-agent/       # Java 25 + OkHttp + Jackson 实现
├── go-agent/         # Go 1.22+ 纯标准库实现
├── ts-agent/         # TypeScript (Node.js 24+) 实现
└── python-agent/     # Python 3.10+ 纯标准库实现
```

## 学习与演进路线

- [x] **第一阶段**：最小 Agent Loop、Tool Calling、基础消息历史管理
- [x] **第二阶段**：OpenAI Chat / OpenAI Responses / Anthropic 三种协议、多轮对话、SSE 流式输出与多语言对照实现
- [x] **第三阶段**：`ReadFile` / `WriteFile` / `EditFile` / `Shell` 等工具与权限审批机制
- [ ] **第四阶段**：Session 持久化、上下文压缩与 Token 统计
- [ ] **第五阶段**：事件总线、插件机制与 Hook
- [ ] **第六阶段**：MCP、SubAgent 与任务调度
- [ ] **第七阶段**：实现 ACP Server，接入外部 Coding Agent 客户端

## 安全说明

- 请仅将请求发送至你信任的模型端点：提示词、多轮对话历史以及工具返回值（包括当前工作目录的非隐藏文件名）都会随 HTTP 请求发送。
- 请始终通过环境变量配置 API Key，不要将密钥写入代码仓库。
