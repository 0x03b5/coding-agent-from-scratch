# Python 3.10+ Coding Agent

> **当前分支：`main`（指向 `prod-sdk`：接近生产环境，官方 SDK + 可观测性与审计）**
>
> 在保留第三阶段 6 个受控工具、工作目录沙箱与权限审批的基础上，将手写 `urllib`/SSE 迁移为官方 `openai` 与 `anthropic` Python SDK，并补齐重试/超时配置、Token 用量与延迟统计、JSONL 工具审计日志以及可配置的本地/云端模型端点。

## 四阶段分支渐进学习路线

1. **`stage-1-basic-loop`**：最小 Agent 循环（单协议工具调用 + 多轮上下文与失败回滚）。
2. **`stage-2-multi-protocol`**：零依赖手写 `urllib` + SSE 生成器，看清 OpenAI Chat / Responses / Anthropic Messages 三种协议的底层报文。
3. **`stage-3-tools-approval`**：在零依赖基础上引入 6 个文件/Shell 工具、工作目录沙箱与人工权限审批。
4. **`prod-sdk` / `main`（当前分支）**：切换为官方 `openai` / `anthropic` SDK，并加入超时/重试、用量统计、错误分类、JSONL 审计日志与灵活的本地模型配置。

## 与上一阶段（`stage-3-tools-approval`）的区别与强化点

| 维度 | Stage 3（`stage-3-tools-approval`） | `prod-sdk` / `main`（当前分支） |
| --- | --- | --- |
| 协议传输与流式解析 | 手写 `urllib.request` + SSE 事件生成器 | 官方 `openai.OpenAI`（Chat / Responses）与 `anthropic.Anthropic`（`messages.create` / `messages.stream`） |
| 依赖管理 | 零第三方依赖 | 新增 `pyproject.toml` 与 `requirements.txt`（声明 `openai>=1.60.0`、`anthropic>=0.45.0`） |
| 可靠性与错误分类 | 固定超时 120s、无重试、透传底层异常 | 支持 `--timeout`、`--max-retries` 透传至官方 SDK，内置 401/403/429/超时/连接错误中文分类（`ApiClientError`） |
| 用量与延迟统计 | 无统计 | 新增 `Usage`、`SessionUsage`，每轮自动累计请求数、输入/输出/总 Token 与耗时，交互模式新增 `/usage` 查看 |
| 工具审计日志 | 仅控制台输出 | 新增 `AuditEvent` 与 `JsonlAuditLogger`，支持 `--audit-log <file>` 将每次工具调用（含拒绝）以 JSONL 落盘 |
| 模型端点配置 | 固定本地默认地址 | 支持 `--base-url` / `--model` 与 `LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY`，兼容 Splash、Ollama、LM Studio、vLLM |
| 保留能力 | 6 个工具、沙箱、`Approver`、`MAX_STEPS = 12` | **全部完整保留**，并保持显式 `__init__`、无 `@dataclass` 魔法与 Java 友好注释 |

## 安装依赖与快速开始

以下命令都在 `python-agent/` 目录运行：

```sh
# 1. 创建虚拟环境并安装官方 SDK
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt

# 2. 离线演示（零 API Key，在临时目录演示只读放行、写入审批、拒绝处理、Token 统计与审计记录）
.venv/bin/python main.py

# 3. 本机 Splash 多轮对话（任选协议，可配置工作目录、审计日志、超时与重试）
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --audit-log /tmp/demo-audit.jsonl
.venv/bin/python main.py --local responses --workspace /tmp/demo-ws --timeout 60 --max-retries 2
.venv/bin/python main.py --local anthropic --workspace /tmp/demo-ws

# 4. 单次提问，关闭流式输出
.venv/bin/python main.py --local chat --no-stream "请调用 runtime_version 查询运行时版本"

# 5. 受控测试目录下跳过交互审批（生产环境慎用）
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --auto-approve
```

交互模式支持以下命令：
- `/usage`：查看当前会话累计的模型请求数、输入/输出/总 Token 与总耗时。
- `/reset`：清空对话历史、本会话自动允许的工具授权以及用量统计。
- `/exit` 或 EOF：退出程序。

## Splash 说明

**Splash** 是面向 macOS / Apple Silicon 的本地大模型推理服务，默认监听 `http://127.0.0.1:18354/v1`，并**同时兼容 OpenAI Chat（`/v1/chat/completions`）、OpenAI Responses（`/v1/responses`）与 Anthropic Messages（`/v1/messages`）三种协议**。

因此 `--local` 模式将 Splash（`http://127.0.0.1:18354/v1`、模型 `local/qwen4`、占位密钥 `"local"`）作为开箱即用的默认预设，方便一条命令对比三种协议的流式输出与工具调用行为。你完全无需安装 Splash，也可通过下方方式随时切换为任意本地推理服务。

## 自行替换本地模型

本地模式（`--local [chat|responses|anthropic]`）的配置优先级如下：

> **命令行参数（`--base-url`、`--model`） > 环境变量（`LOCAL_BASE_URL`、`LOCAL_MODEL`、`LOCAL_API_KEY`） > 默认预设（`http://127.0.0.1:18354/v1`、`local/qwen4`、`"local"`）**

安全与兼容性约定：
- `--local` 模式**严格隔离云端密钥**：只读取 `LOCAL_API_KEY`（缺省 `"local"`），绝不会读取 `OPENAI_API_KEY` 或 `ANTHROPIC_API_KEY`。
- URL 自动规范化：使用 `--local anthropic` 时会自动剥离尾部的 `/v1/messages` 或 `/v1`，让 Anthropic SDK 正确请求 `/v1/messages`；访问 `127.0.0.1`、`localhost` 或 `::1` 时自动绕过系统代理。

### 方式一：命令行参数（推荐快速切换）

```sh
# Ollama（默认端口 11434）
.venv/bin/python main.py --local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5:7b "你好"

# LM Studio（默认端口 1234）
.venv/bin/python main.py --local chat --base-url http://127.0.0.1:1234/v1 --model qwen2.5-coder-7b-instruct "你好"

# vLLM（默认端口 8000）
.venv/bin/python main.py --local chat --base-url http://127.0.0.1:8000/v1 --model Qwen/Qwen2.5-7B-Instruct "你好"

# Splash（默认即 http://127.0.0.1:18354/v1 与 local/qwen4，也可显式覆盖模型）
.venv/bin/python main.py --local anthropic --base-url http://127.0.0.1:18354/v1 --model local/qwen4 "你好"
```

### 方式二：环境变量（适合固定环境或联调测试）

```sh
# 切换为 Ollama
export LOCAL_BASE_URL=http://127.0.0.1:11434/v1
export LOCAL_MODEL=qwen2.5:7b
# 如本地网关开启了鉴权，可额外设置（否则默认 "local"）
# export LOCAL_API_KEY=your-local-token
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws

# 切换为 LM Studio
LOCAL_BASE_URL=http://127.0.0.1:1234/v1 LOCAL_MODEL=qwen2.5-coder-7b-instruct .venv/bin/python main.py --local chat

# 切换为 vLLM
LOCAL_BASE_URL=http://127.0.0.1:8000/v1 LOCAL_MODEL=Qwen/Qwen2.5-7B-Instruct .venv/bin/python main.py --local chat

# 恢复默认 Splash（取消 LOCAL_* 变量即可）
unset LOCAL_BASE_URL LOCAL_MODEL LOCAL_API_KEY
.venv/bin/python main.py --local chat
```

## 工具与安全边界

| 工具 | 风险级别 | 默认策略 | 说明 |
| --- | --- | --- | --- |
| `runtime_version` | `read_only` | 自动放行 | 返回 `platform.python_version()` |
| `list_files` | `read_only` | 自动放行 | 列出工作目录内最多 50 个非隐藏条目（目录加 `/`） |
| `read_file` | `read_only` | 自动放行 | 按 `offset`/`limit` 读取 UTF-8 文本，带行号，超出 16KB 截断 |
| `write_file` | `write` | 需审批 | 工作目录内写入 UTF-8 文件，必要时自动创建父目录 |
| `edit_file` | `write` | 需审批 | 精确替换 `old_text` → `new_text`，要求唯一匹配 |
| `shell` | `exec` | 需审批 | 在 `workspace_root` 下执行命令，默认超时 15s（上限 60s），输出截断至 8KB |

> **平台说明**：`shell` 工具默认面向 **macOS / Linux** 环境（通过系统 Shell 执行命令）；在 **Windows** 上建议在 **WSL** 或 **Git Bash** 环境中运行。

## 从 Java 对照阅读

`main.py` → `agent.py` → `tools.py` → `client.py`

- `client.py` 对应 Java 使用官方 OpenAI / Anthropic Java SDK 的客户端适配层：不再手写 SSE 状态机，而是直接复用 `OpenAI.chat.completions.create`、`OpenAI.responses.create` 与 `Anthropic.messages.stream`。
- `Usage`、`SessionUsage`、`AuditEvent`、`Call`、`Reply`、`Client` 均使用显式 `__init__` / `__repr__` / `__eq__`，便于从 Java POJO 视角直接对照。
- `JsonlAuditLogger` 实现了 `__call__(self, event)`（类似 Java 的 `Consumer<AuditEvent>`），每次工具调用（无论放行、报错还是被用户拒绝）都会追加一行 JSON 到 `--audit-log` 文件。

## 其他云端模型服务

省略 `--local` 并提供问题或 `--interactive`。`--base-url` 与 `--model` 同样优先生效，API Key 只从环境变量读取：

| AGENT_PROTOCOL | 端点环境变量（可被 `--base-url` 覆盖） | 必填环境变量（模型可被 `--model` 覆盖） |
| --- | --- | --- |
| chat | `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| responses | `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| anthropic（默认） | `ANTHROPIC_BASE_URL`（默认 `https://api.anthropic.com`，也兼容 `ANTHROPIC_MESSAGES_URL`） | `ANTHROPIC_MODEL`、`ANTHROPIC_API_KEY` |

## 测试

```sh
# 零密钥单元测试 + 本地回环 HTTP 真实官方 SDK 端到端测试
.venv/bin/python -m unittest -v

# 联调本机 Splash（或通过 LOCAL_BASE_URL / LOCAL_MODEL 指定的兼容本地服务）
SPLASH_TEST=1 .venv/bin/python -m unittest -v
```

离线测试包含本地 `ThreadingHTTPServer` 模拟端点，无需外部网络或 API Key 即可真实走通官方 `openai`（Chat / Responses）和 `anthropic`（Messages）SDK 的流式、非流式、工具调用、Token 统计与错误分类，同时覆盖配置优先级、云端密钥隔离、URL 规范化、回环代理绕过以及全部 Stage 3 工具、沙箱、审批与 JSONL 审计测试。
