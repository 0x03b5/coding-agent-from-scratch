# TypeScript · Node.js 24+ Coding Agent

> **当前分支：`stage-2-multi-protocol`（第二阶段：手写 HTTP/SSE 多协议与流式输出）**
>
> **与第一阶段的区别与强化点**：
> - 基于 Node.js 24 原生 `fetch` 与异步生成器（`async function*`）零依赖实现 OpenAI Chat、OpenAI Responses、Anthropic Messages 三种协议的普通响应与 SSE 流式解析。
> - 支持多轮会话历史保留、失败回滚、`/reset` 与 `/exit` 交互，以及多工具调用参数分片组装与按 ID 回填。
> - 保持受控只读工具（`list_files` / `runtime_version`）和严格 TypeScript 类型检查，便于对照 Java 理解异步流。
> - 后续进阶请查看分支 `stage-3-tools-approval`（文件/Shell 工具与权限审批）与 `prod-sdk`（官方 SDK 生产化实现）。

独立命令行示例。直接使用语言自带的 HTTP、JSON 和流式读取能力，无需 AI SDK。以下命令都在本模块目录运行。

## 快速开始

```sh
# 离线演示。模拟模型请求，真实查询当前运行时版本。
node main.ts

# 本机 Splash 多轮对话，任选一种协议
node main.ts --local chat
node main.ts --local responses
node main.ts --local anthropic

# 单次提问，关闭流式输出
node main.ts --local chat --no-stream "请调用工具查询运行时版本"
```

`--local` 使用 `http://127.0.0.1:18354/v1` 的 `local/qwen4`，不发送云端密钥。用 `splash status` 确认本机服务可用。`--interactive` 可在单次提问后继续输入。`/reset` 清空会话，`/exit` 或 EOF 退出。只有本进程保留历史。

建议依次输入：

```text
记住项目代号 MANGO-725。
请调用 command 工具，参数为 {"command":"runtime_version"}。只回答工具返回的完整版本。
刚才的项目代号是什么？
/reset
/exit
```

## 从 Java 对照阅读

main.ts → agent.ts → client.ts

先在 `Agent.send` 停下。`await` 等待当前异步操作完成，`emit` 是文本回调，类似 Java 的 `Consumer<String>`。`for await` 从异步流逐个取事件。Node 24 能直接运行这里的 TypeScript；仅静态检查需要先 `npm ci`，再 `npm run check`。

外层命令行循环每次接收一个用户问题。内层 Agent Loop 每次请求一次模型，若有工具调用，就按调用 ID 回填全部结果，再请求模型。每个问题最多 8 次请求。工具参数需要等完整响应结束后才解析执行；普通文本到达就显示。失败时不会提交半轮历史，已显示的文字不能撤回。

只开放 `runtime_version` 和 `list_files` 两项只读操作。后者只列工作目录前 50 个非隐藏条目，不读取文件内容，不执行任意命令。

## 其他模型服务

省略 `--local` 并提供问题或 `--interactive`。密钥只从环境变量读取。只连接可信服务，提示词、消息历史和工具返回的文件名会发送至对应端点。

| AGENT_PROTOCOL | 端点 | 必填环境变量 |
| --- | --- | --- |
| chat | OPENAI_BASE_URL 后加 /chat/completions | OPENAI_MODEL、OPENAI_API_KEY |
| responses | OPENAI_BASE_URL 后加 /responses | OPENAI_MODEL、OPENAI_API_KEY |
| anthropic（默认） | ANTHROPIC_MESSAGES_URL 完整地址 | ANTHROPIC_MODEL、ANTHROPIC_API_KEY |

默认基地址为 `https://api.openai.com/v1`，Anthropic 默认 `https://api.anthropic.com/v1/messages`。示例仅覆盖文本和客户端函数工具，未实现持久化、上下文压缩或多用户隔离。

## 测试

```sh
node --test *.test.ts
SPLASH_TEST=1 node --test *.test.ts
```

第一条不需要模型。第二条额外运行三个协议的三轮对话，校验流式文本、工具返回值和非流式的历史记忆。第二轮测试使用 tool_choice 请求工具，普通对话由模型自行决定。模型输出仍可能有随机性。
