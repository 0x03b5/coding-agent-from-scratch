# coding-agent-from-scratch

从零手写到生产级 Coding Agent 的**四语言渐进式学习仓库**（**Java、Go、TypeScript、Python**）：从第一阶段的极简 Mini Agent 起步，按 Git 分支一步步演进至生产级 Coding Agent。

**当前分支：`stage-1-basic-loop`（Stage 1 · Mini Agent 起步：最小单轮 Agent Loop 与基础工具调用）**

## 分支学习路径（由浅入深）

仓库按演进阶段划分为五个递进分支，建议按顺序切换阅读：

1. **`stage-1-basic-loop`**（当前分支）（**Stage 1 · Mini Agent 起步**）：零 AI 框架、零厂商 SDK，单轮提问、单一非流式协议（Anthropic Messages）、单一受控只读工具，几十行代码看穿最小 Agent Loop 核心闭环。
2. **`stage-2-multi-protocol`**：零 AI 框架、零厂商 SDK，纯手写 HTTP + JSON + SSE，掌握三种主流协议适配、多轮对话回滚与流式工具调用。
3. **`stage-3-tools-approval`**：仍保持零 SDK，新增真实编码工具（`read_file` / `write_file` / `edit_file` / `shell` / `list_files` / `runtime_version`）、工作目录沙箱边界与交互式权限审批机制。
4. **`main` / `prod-sdk`**：在第三阶段能力之上，改用各语言官方 OpenAI / Anthropic SDK 实现，补齐重试、超时、本地模型配置化、Token 用量统计（`/usage`）与结构化 JSONL 工具审计日志（`--audit-log`）。
5. **`stage-4-session-context`**：在官方 SDK 基础上，补齐长会话必备的 Session 磁盘持久化（保存/恢复/列举）、按轮次边界安全的上下文压缩（自动 + 手动 `/compact`）与上下文 Token 预算监控。

## 本阶段定位（为什么先从第一阶段开始读？）

很多初学者一上来直接看流式 SSE、多协议适配、文件沙箱或大框架源码，容易被周边工程细节淹没。本分支刻意做减法，**只保留理解一个 Agent 最本质的四件事**：

1. **消息列表（`messages`）**：如何把用户问题、模型的工具调用决策（`tool_use`）与本地工具执行结果（`tool_result`）按顺序串成上下文。
2. **核心循环（`AgentLoop`）**：最多 8 步循环——调模型 → 若无工具调用直接结束 → 若有工具调用则执行并按调用 ID 回填 → 再次调模型。
3. **只读工具协议（`command`）**：通过极简 JSON Schema 告诉模型有哪些受控只读能力（`list_files`、`java_version` / `runtime_version`），模型决策，本地代码执行。
4. **单协议非流式 HTTP 请求**：直接用各语言自带 HTTP 客户端发送一次标准 JSON 请求到 `/v1/messages`，清晰看到请求体与响应体原貌。

> 看完本分支后，可切换 `git checkout stage-2-multi-protocol`（或执行 `git diff --stat stage-1-basic-loop stage-2-multi-protocol`），直观对比如何一步步长出流式输出、多轮会话与多协议支持。

## 语言模块总览

四个模块彼此独立、结构对齐，方便从你最熟悉的 Java 视角逐行对照 Go / TypeScript / Python：

| 模块 | 语言与运行环境 | 运行时外部依赖 | 核心源码文件 | 详细说明 |
| --- | --- | --- | --- | --- |
| [`java-agent`](./java-agent) | Java 25 + Maven | 仅 Jackson（HTTP 用 JDK 自带 `HttpClient`） | `AgentContext`、`Agent`、`AgentLoop`、`Message`、`LlmClient`、`AnthropicClient`、`CommandTool` | [README](./java-agent/README.md) |
| [`go-agent`](./go-agent) | Go 1.22+ | 无（纯标准库） | `main.go`、`agent.go`、`client.go` | [README](./go-agent/README.md) |
| [`ts-agent`](./ts-agent) | TypeScript（Node.js 24+） | 无（`devDependencies` 仅用于类型检查） | `main.ts`、`agent.ts`、`client.ts` | [README](./ts-agent/README.md) |
| [`python-agent`](./python-agent) | Python 3.10+ | 无（纯标准库） | `main.py`、`agent.py`、`client.py` | [README](./python-agent/README.md) |

## 核心工作流

```text
用户单次提问（无多轮历史）
   │
   ▼
┌──────────────────────────────────────────────┐
│  Agent Loop（单次提问内部循环，最多 8 步）       │
│                                              │
│  1. 发送非流式 HTTP JSON 请求到 /v1/messages   │
│  2. 解析助手回复（文本 + tool_use 列表）       │
│     ├─ 无 tool_use ──▶ 返回最终回答，循环结束  │
│     └─ 有 tool_use ──▶ 执行本地只读 command   │
│                        按 tool_use_id 回填    │
│                        进入下一轮模型推理     │
└──────────────────────────────────────────────┘
```

## 快速开始

### 1. 离线演示（无需 API Key 或本地模型）

直接不带参数运行，即可用模拟模型跑通完整 Agent Loop 并真实执行本地只读工具，非常适合打断点单步调试：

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

### 2. 本机 Splash 联调（`--local`）

如本机已启动 Splash（`http://127.0.0.1:18354/v1/messages`，模型 `local/qwen4`），无需密钥即可发起单次真实提问：

```sh
cd java-agent   && mvn -q compile exec:java -Dexec.args="--local 请查询当前 Java 版本"
cd go-agent     && go run . --local "请查询当前 Go 版本"
cd ts-agent     && node main.ts --local "请查询当前 Node.js 版本"
cd python-agent && python3 main.py --local "请查询当前 Python 版本"
```

### 3. 接入 Anthropic 或兼容协议服务

不加 `--local` 时，从环境变量读取配置（切勿将密钥写入代码）：

- `ANTHROPIC_API_KEY`（必填）
- `ANTHROPIC_MODEL`（必填）
- `ANTHROPIC_MESSAGES_URL`（可选，默认 `https://api.anthropic.com/v1/messages`）

## 运行测试

所有模块都内置不依赖外部 API Key 的单元测试（含本地回环 HTTP 协议测试）：

```sh
# Java
cd java-agent && mvn test

# Go
cd go-agent && go test -count=1 ./...

# TypeScript
cd ts-agent && npm run check && node --test *.test.ts

# Python
cd python-agent && python3 -m unittest -v
```

## 演进路线

- [x] **第一阶段（当前分支 `stage-1-basic-loop`）**：最小单轮 Agent Loop、基础 Tool Calling、非流式单协议与离线调试
- [ ] **第二阶段（分支 `stage-2-multi-protocol`）**：OpenAI Chat / Responses / Anthropic 三协议、多轮对话回滚与 SSE 流式输出
- [ ] **第三阶段（分支 `stage-3-tools-approval`）**：`ReadFile` / `WriteFile` / `EditFile` / `Shell` 工具、工作目录沙箱与权限审批
- [ ] **生产化演进（分支 `prod-sdk`）**：官方 OpenAI / Anthropic SDK、重试/超时、Token 统计（`/usage`）与 JSONL 工具审计日志
