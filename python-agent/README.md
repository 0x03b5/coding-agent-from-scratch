# Python 3.10+ Coding Agent

> **当前分支：`stage-1-basic-loop`（Stage 1 · Mini Agent 起步：最小单轮 Agent Loop 与基础工具调用）**
>
> 零第三方依赖、仅 3 个核心源码文件（`main.py` → `agent.py` → `client.py`），用最直白的代码跑通“提问 → 模型请求工具 → 本地执行并回填结果 → 给出最终回答”的完整闭环。

## 为什么第一阶段如此克制

为了先看清 **Agent Loop** 本身的本质，本分支刻意只保留最小核心：
- **单轮执行**：每次运行只处理一个问题，不维护跨轮对话历史，也没有交互式 REPL。
- **单一协议、非流式**：只用标准库 `urllib.request` + `json` 对接 Anthropic Messages API（`/v1/messages`），一次收完 JSON，无需处理 SSE 分片。
- **单一受控只读工具**：仅开放 `command` 工具的 `runtime_version` 与 `list_files` 两项固定只读操作，绝不执行任意 Shell 命令。
- **无魔法写法**：所有数据类（`Call`、`Reply`、`AnthropicClient`）都显式编写 `__init__`、`__repr__`、`__eq__`，不使用 `@dataclass`，零第三方依赖。

## 四阶段渐进学习路线

1. **`stage-1-basic-loop`（当前分支）**：最小单轮 Agent Loop + 非流式 Anthropic + 固定只读工具。
2. **`stage-2-multi-protocol`**：扩展多协议适配（OpenAI Chat / OpenAI Responses / Anthropic Messages）、手写 SSE 逐帧流式输出、多轮对话记忆与异常回滚、交互式命令行（`/reset`、`/exit`）。
3. **`stage-3-tools-approval`**：升级为 6 个文件/Shell 工具、工作目录沙箱（防御路径穿越与符号链接逃逸）与人工权限审批。
4. **`prod-sdk`**：切换为官方 OpenAI / Anthropic Python SDK，补充超时重试、Token 用量与延迟统计以及 JSONL 工具审计日志。

## 快速开始

以下命令都在 `python-agent/` 目录运行（直接使用系统 `python3`，无需安装任何依赖）：

```sh
# 离线演示：模拟模型发起 runtime_version 工具调用并本地真实执行
python3 main.py

# 对接本机 Splash（http://127.0.0.1:18354/v1/messages，模型 local/qwen4，无需 API Key）
python3 main.py --local "请调用 command 工具查询当前 Python 版本"

# 对接云端 Anthropic 服务（通过环境变量配置）
export ANTHROPIC_API_KEY="sk-ant-..."
export ANTHROPIC_MODEL="claude-sonnet-4-20250514"
python3 main.py "列出当前目录有哪些文件"
```

可选环境变量：`ANTHROPIC_MESSAGES_URL`（默认 `https://api.anthropic.com/v1/messages`）。

## 从 Java 对照阅读

按 `main.py` → `agent.py` → `client.py` 顺序通读即可：

- `Agent.send(question)` 是整个程序的心脏：构造 `messages` 列表，在最多 `MAX_STEPS = 8` 次的循环里反复调用 `self.complete(messages)`（类比 Java 的函数式接口 `Function<List<Message>, Reply>`），直到模型不再返回 `calls`。
- `Call`、`Reply`、`AnthropicClient` 显式编写 `__init__` / `__repr__` / `__eq__`，直接对应 Java 的构造方法、`toString()` 与 `equals()`。
- `AnthropicClient.complete` 中的 `with build_opener(...).open(...) as response:` 对应 Java 的 `try-with-resources`，退出代码块时自动关闭连接；并对 `stop_reason` 做严格校验（有工具调用必为 `tool_use`，否则必为 `end_turn`，拦截 `max_tokens` 截断）。

## 下一步：第二阶段（`stage-2-multi-protocol`）会增加什么

切换到 `stage-2-multi-protocol` 后，你将看到如何在不引入 AI 框架的前提下继续演进：
- 同时适配 OpenAI Chat Completions、OpenAI Responses 和 Anthropic Messages 三种协议；
- 用 Python 生成器（`yield`）实现 SSE 流式解析与工具参数分片拼接；
- 升级为多轮交互对话（保留上下文、异常回滚、`/reset` 与 `/exit`）。

## 测试

```sh
python3 -m unittest -v
```

全部测试零外部依赖、零 API Key，覆盖直接作答、多工具调用与 `tool_use_id` 对齐、非法工具/参数错误回传、`MAX_STEPS = 8` 上限保护，以及基于本地 `ThreadingHTTPServer` 的真实 `/v1/messages` JSON 请求/响应与 `max_tokens` 截断校验。
