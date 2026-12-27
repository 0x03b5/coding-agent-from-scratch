# Python 3.10+ Coding Agent

> **当前分支：`stage-4-session-context`（第四阶段：Session 持久化、上下文压缩与 Token 预算监控）**
>
> 在 `prod-sdk` / `main`（官方 SDK、6 个受控工具、工作目录沙箱、人工审批、用量统计、JSONL 审计日志与可配置本地模型）的基础上，新增零额外依赖的会话持久化（JSON 原子写入）、跨进程恢复、上下文 Token 估算与按轮次边界的自动/手动上下文压缩。

## 五阶段分支渐进学习路线

1. **`stage-1-basic-loop`**：最小 Agent 循环（单协议工具调用 + 多轮上下文与失败回滚）。
2. **`stage-2-multi-protocol`**：零依赖手写 `urllib` + SSE 生成器，看清 OpenAI Chat / Responses / Anthropic Messages 三种协议的底层报文。
3. **`stage-3-tools-approval`**：在零依赖基础上引入 6 个文件/Shell 工具、工作目录沙箱与人工权限审批。
4. **`prod-sdk` / `main`**：切换为官方 `openai` / `anthropic` SDK，加入超时/重试、用量统计、错误分类、JSONL 审计日志与灵活的本地模型配置。
5. **`stage-4-session-context`（当前分支）**：新增 `session.py` 实现本地会话持久化、跨实例恢复、上下文窗口 Token 预算监控以及不拆散工具调用对的两级上下文压缩。

## 与上一阶段（`prod-sdk` / `main`）的区别与强化点

| 维度 | 上一阶段（`prod-sdk` / `main`） | `stage-4-session-context`（当前分支） |
| --- | --- | --- |
| 会话持久化 | 对话仅驻留内存，进程退出即丢失 | 新增 `SessionStore` 与 `SessionRecord`，每轮成功后原子写入 `<session_dir>/<session_id>.json`（临时文件 + `os.replace`），失败回滚不破坏落盘文件 |
| 跨进程恢复 | 不支持 | 新增 `--session`、`--session-dir`、`--resume` 与 `/sessions`、`/save`、`/load <id>`；恢复会话时保留历史、用量与压缩计数，并清空 `session_approved_tools` 防止权限跨会话泄漏 |
| 上下文预算监控 | 仅统计历史调用 Token 累计值 | 新增零依赖确定性估算器 `estimate_tokens()` 与 `ContextStats`，支持 `--max-context-tokens`（默认 `32000`），`/usage` 升级展示会话 ID、估算上下文占用率与压缩次数 |
| 上下文压缩 | 长对话无自动裁剪机制 | 按真实用户消息边界切分原子轮次（绝不拆散三协议的 `tool_call` 与 `tool_result`），超过 75% 预算自动压缩较早轮次并完整保留最近 2 轮；支持主模型摘要 + 确定性抽取回退及 `/compact` 手动触发 |
| 保留能力 | 官方 SDK、6 个工具、沙箱、审批、审计、可配置模型 | **全部完整保留**，零新增外部依赖，保持显式 `__init__`/`__repr__`/`__eq__`（无 `@dataclass`）与 Java 对照注释 |

## 安装依赖与快速开始

以下命令都在 `python-agent/` 目录运行：

```sh
# 1. 创建虚拟环境并安装官方 SDK
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt

# 2. 离线演示（零 API Key：多轮工具与审批 -> 会话落盘 -> 新 Agent 恢复 -> 上下文压缩 -> 用量与审计）
.venv/bin/python main.py

# 3. 本机 Splash 多轮对话（自动持久化会话并开启上下文预算监控）
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --session my-task
.venv/bin/python main.py --local responses --workspace /tmp/demo-ws --max-context-tokens 16000
.venv/bin/python main.py --local anthropic --workspace /tmp/demo-ws --audit-log /tmp/demo-audit.jsonl

# 4. 恢复上次会话或指定会话继续对话
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --resume
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --session my-task --resume

# 5. 自定义会话目录与受控环境自动审批（生产环境慎用 --auto-approve）
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --session-dir /tmp/my-sessions --auto-approve
```

### 新增 CLI 参数

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `--session <id>` | 自动生成（如 `20261227-172000-a1b2`） | 指定会话 ID，严格校验 `^[a-zA-Z0-9._-]{1,64}$` 并禁止 `..` 路径穿越 |
| `--session-dir <dir>` | `<workspace>/.agent/sessions` | 会话 JSON 文件保存目录 |
| `--resume` | 关闭 | 启动时恢复已有会话（搭配 `--session` 恢复指定会话，否则恢复最近修改会话） |
| `--max-context-tokens <n>` | `32000` | 上下文窗口 Token 预算上限，估算值达到 `75%` 时自动压缩较早轮次 |

### 交互模式（REPL）命令

- `/usage`：查看当前 `session_id`、累计请求与 Token/延迟统计、上下文估算占用（`~X / Y (Z%)`）以及压缩次数。
- `/sessions`：按更新时间倒序列出目录中所有已保存会话（当前会话以 `*` 标出）。
- `/save`：立即将当前会话原子写入磁盘并打印文件路径。
- `/load <id>`：切换到另一个已保存会话（自动清空本会话工具自动授权 `session_approved_tools`）。
- `/compact`：立即手动压缩较早轮次（保留最近 2 轮），打印压缩前后消息数与估算 Token 变化。
- `/reset`：清空对话历史、本会话自动允许的工具授权、用量统计与压缩计数。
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

```sh
# Ollama（默认端口 11434）
.venv/bin/python main.py --local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5:7b "你好"

# LM Studio（默认端口 1234）
.venv/bin/python main.py --local chat --base-url http://127.0.0.1:1234/v1 --model qwen2.5-coder-7b-instruct "你好"

# vLLM（默认端口 8000）
.venv/bin/python main.py --local chat --base-url http://127.0.0.1:8000/v1 --model Qwen/Qwen2.5-7B-Instruct "你好"

# 或通过环境变量持久化本地模型配置
LOCAL_BASE_URL=http://127.0.0.1:11434/v1 LOCAL_MODEL=qwen2.5:7b .venv/bin/python main.py --local chat --resume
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

`main.py` → `agent.py` → `session.py` → `tools.py` → `client.py`

- **`session.py`**：对应 Java 的 `SessionRepository` + `ContextCompactor`：
  - `SessionRecord`、`SessionSummary`、`CompactionResult`、`ContextStats` 均采用显式 `__init__` / `__repr__` / `__eq__` 与 `to_dict()` / `from_dict()`（类似 Java POJO + Jackson 序列化），不使用 `@dataclass` 魔法。
  - `SessionStore.save()` 采用同目录临时文件 + `fsync` + `os.replace()` 原子替换（类似 Java `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`），保证异常中断不会损坏会话文件。
  - `group_history_turns()` 与 `compact_history()` 按真实用户文本消息切分轮次（刻意排除 Anthropic 的 `tool_result` 列表和 Responses 的 `function_call_output`），保证任何协议的工具调用与结果成对保留。
- **`agent.py`**：`Agent.send()` 采用事务式提交——先在 `pending` 副本上完成自动压缩与多步工具循环，只有整轮成功后才提交 `history`、`usage`、`compactions` 并落盘，任何失败均完整回滚。
- **`client.py`**：基于官方 OpenAI / Anthropic Python SDK 封装三种协议、重试、超时、Token 采集与错误分类。

## 其他云端模型服务

省略 `--local` 并提供问题或 `--interactive`。`--base-url` 与 `--model` 同样优先生效，API Key 只从环境变量读取：

| AGENT_PROTOCOL | 端点环境变量（可被 `--base-url` 覆盖） | 必填环境变量（模型可被 `--model` 覆盖） |
| --- | --- | --- |
| chat | `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| responses | `OPENAI_BASE_URL`（默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| anthropic（默认） | `ANTHROPIC_BASE_URL`（默认 `https://api.anthropic.com`，也兼容 `ANTHROPIC_MESSAGES_URL`） | `ANTHROPIC_MODEL`、`ANTHROPIC_API_KEY` |

## 测试

```sh
# 零密钥单元测试 + 本地回环 HTTP 官方 SDK 端到端测试 + Stage 4 会话与压缩测试
.venv/bin/python -m unittest -v

# 联调本机 Splash（或通过 LOCAL_BASE_URL / LOCAL_MODEL 指定的兼容本地服务）
SPLASH_TEST=1 .venv/bin/python -m unittest -v
```

测试套件包含 `test_agent.py`（全部 Stage 3 + `prod-sdk` 协议/工具/沙箱/审批/审计/配置测试）与 `test_session.py`（Stage 4 会话持久化、原子写、路径穿越防护、跨实例恢复、失败回滚、Token 估算、三协议轮次边界压缩与自动/手动压缩测试）。
