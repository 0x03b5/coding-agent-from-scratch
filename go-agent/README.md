# Go 1.22+ Coding Agent（第一阶段：最小单轮 Agent Loop）

> **当前分支：`stage-1-basic-loop`（Stage 1 · Mini Agent 起步：最小单轮 Agent Loop 与基础工具调用）**
>
> **本阶段刻意保持极简**：
> - **只有 3 个核心源码文件**（`main.go` → `agent.go` → `client.go`），零第三方依赖，纯 Go 标准库（`net/http` + `encoding/json`）。
> - **只做单轮问答 + 非流式 Anthropic Messages API（`/v1/messages`）**：去掉多协议适配、SSE 流式解析、多轮 REPL、文件写入与 Shell 执行，让你用最短时间单步看懂 **Agent Loop 与 Tool Calling 的本质**。
> - **安全只读边界**：仅开放 `command` 工具的 2 个固定只读操作（`runtime_version` 与 `list_files`），模型输入绝不进入 Shell。

## 四阶段学习路线

1. **`stage-1-basic-loop`（当前分支）**：最小单轮 Agent Loop + 非流式 Anthropic `/v1/messages` + 2 个只读工具。
2. **`stage-2-multi-protocol`**：扩展 OpenAI Chat Completions / OpenAI Responses / Anthropic 三协议，加入手写 SSE 流式输出与多轮对话 REPL（`/reset`、`/exit`）。
3. **`stage-3-tools-approval`**：升级为 6 个文件/Shell 工具、工作目录沙箱（防路径穿越与符号链接逃逸）和 fail-closed 权限审批（`[y]/[a]/[n]`）。
4. **`prod-sdk`**：切换官方 OpenAI & Anthropic Go SDK，补齐超时重试、Token/耗时统计（`/usage`）、错误分类与 JSONL 工具审计日志。

以下命令均在 `go-agent/` 目录运行。

## 快速开始

```sh
# 离线演示（无需 API Key）：模拟模型发起 tool_use，本地真实查询 Go 版本后汇总输出
go run .

# 对接本机 Splash 服务（http://127.0.0.1:18354/v1/messages，模型 local/qwen4）
go run . --local "请调用 command 工具查询当前 Go 运行时版本"

# 对接云端 Anthropic Messages API（从环境变量读取密钥与模型）
export ANTHROPIC_API_KEY="sk-ant-..."
export ANTHROPIC_MODEL="claude-sonnet-4-5"
go run . "请列出当前目录有哪些文件"
```

可选环境变量 `ANTHROPIC_MESSAGES_URL`（默认 `https://api.anthropic.com/v1/messages`）。本阶段每次执行只回答一个问题，不提供交互式多轮循环。

## 从 Java 对照阅读

按入口顺着读完 3 个文件即可掌握完整数据流：`main.go` → `agent.go` → `client.go`

- **`main.go`（入口与离线演示）**：无参数时传入模拟函数 `demo`；有参数时用 `configure(local)` 创建 `Client`，再把 `client.Complete` 传给 `Agent`（类似 Java 的方法引用 `client::complete`）。
- **`agent.go`（核心 Agent Loop）**：重点看 `Agent.Send`：
  1. 用用户问题初始化 `messages`（`[]Object`，类似 Java 的 `List<Map<String, Object>>`）。
  2. 最多循环 `maxSteps`（8）次，每次调用 `a.Complete(messages)` 并把模型返回的 `reply.Items` 追加进 `messages`。
  3. 如果 `reply.Calls` 为空，说明模型已输出最终答案，直接返回；否则执行 `execute(call)`，按 Anthropic 协议把所有工具结果打包成带 `tool_use_id` 和 `is_error` 的 `user` 消息回填，进入下一轮循环。
- **`client.go`（非流式 HTTP 客户端）**：手写 `http.NewRequest` + `json.Marshal` 调用 `/v1/messages`，`defer res.Body.Close()` 类似 Java 的 `try-with-resources`；`parseAnthropicReply` 提取 `text` 与 `tool_use` 块，并严格校验 `stop_reason`（有工具调用须为 `tool_use`，无工具调用须为 `end_turn`，遇到 `max_tokens` 截断直接报错）。

## 下一阶段（`stage-2-multi-protocol`）会增加什么？

读懂本阶段后，切换到 `stage-2-multi-protocol` 分支可以看到：
- 新增 `stream.go` 手写 SSE 逐行解析器，支持普通文本边到边打印、工具参数按 `index` 交错拼接以及断流保护。
- `client.go` 扩展支持 OpenAI Chat Completions、OpenAI Responses 与 Anthropic Messages 三种协议。
- `Agent` 开始维护多轮对话历史（失败自动回滚不污染上下文），`main.go` 增加多轮交互 REPL（`/reset`、`/exit`）。

## 测试

```sh
go test -v -count=1 ./...
```

全部单测无需外部 API Key，覆盖直出回答、多工具并行 ID 匹配、未知工具/非法参数错误回传、8 步上限保护，以及基于 `net/http/httptest` 的真实 Anthropic `/v1/messages` HTTP 编解码与 `stop_reason=max_tokens` 拒收校验。
