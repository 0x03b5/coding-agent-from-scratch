# TypeScript · Node.js 24+ Coding Agent

> **当前分支：`stage-1-basic-loop`（Stage 1 · Mini Agent 起步：最小单轮 Agent Loop 与基础工具调用）**
>
> **本阶段刻意保持极简**：
> - 只保留 3 个核心源码文件（`main.ts` → `agent.ts` → `client.ts`），零运行时依赖，直接使用 Node.js 24 原生 TypeScript 执行与内置 `fetch`。
> - 仅实现**单轮提问**与**非流式 Anthropic Messages API（`/v1/messages`）**，没有多轮 REPL、SSE 流式解析或复杂工具沙箱，方便把全部注意力放在最核心的 **Agent Loop + Tool Calling** 闭环上。
> - 工具仅开放受控只读白名单 `command`（`runtime_version` 与 `list_files`），避免一开始引入高风险操作。
> - 完整学习路线：`stage-1-basic-loop`（当前） → `stage-2-multi-protocol`（三协议 + 多轮会话 + SSE 流式） → `stage-3-tools-approval`（6 个文件/Shell 工具 + 工作区沙箱 + 权限审批） → `prod-sdk`（官方 SDK + 用量与审计）。

独立命令行示例。以下命令都在本模块目录运行。

## 快速开始

```sh
# 离线演示：模拟模型发出一次 tool_use，本地真实执行 runtime_version 并回填结果
node main.ts

# 连接本机 Splash（http://127.0.0.1:18354/v1/messages，模型 local/qwen4，无需 API Key）
node main.ts --local "请调用工具查询当前 Node.js 版本"

# 连接云端 Anthropic Messages API
export ANTHROPIC_API_KEY="你的密钥"
export ANTHROPIC_MODEL="claude-sonnet-4-5"
node main.ts "请调用工具列出当前目录的文件"
```

可选环境变量 `ANTHROPIC_MESSAGES_URL`（默认 `https://api.anthropic.com/v1/messages`）。

## 从 Java 对照阅读

按 `main.ts` → `agent.ts` → `client.ts` 顺序通读即可掌握整个闭环：

- **`main.ts`**：程序入口。无参数时跑离线演示；有参数时调用一次 `agent.send(question)` 并打印结果。
- **`agent.ts`**：核心 `Agent.send` 单轮循环（最多 `MAX_STEPS = 8` 步）：
  1. 把用户问题放进 `messages` 数组，调 `await this.complete(messages)` 请求模型。
  2. 若 `reply.calls` 为空，返回最终文本结束循环。
  3. 若模型请求调用工具，通过 `execute` 按白名单执行，把结果打包成 Anthropic `tool_result` 消息并按 `tool_use_id` 回填，再进入下一次循环。
  - 类型对照：`Item`（`Record<string, unknown>`）相当于 Java 的 `Map<String, Object>`；`private readonly` 相当于 `private final`；`Complete` 函数类型相当于 Java 的单方法函数式接口。
- **`client.ts`**：非流式 Anthropic HTTP 客户端，使用内置 `fetch` 发送 JSON 请求，校验 `stop_reason`（有工具调用时必须是 `tool_use`，最终文本必须是 `end_turn`），并解析成统一的 `Reply`。

## 下一阶段（`stage-2-multi-protocol`）会增加什么

掌握本阶段的单轮循环后，切换到 `stage-2-multi-protocol` 分支可以看到：
- 扩展至三种协议：OpenAI Chat Completions、OpenAI Responses、Anthropic Messages。
- 新增多轮对话 REPL（`/reset`、`/exit`）、失败不污染历史的回滚保护。
- 手写基于 `async function*` 的 SSE 流式输出与分片工具参数拼接。

## 测试与检查

```sh
# 运行单元测试（无需 API Key，包含本地回环 HTTP 测试）
node --test *.test.ts

# 严格 TypeScript 类型检查（需先 npm ci 安装 devDependencies）
npm run check
```
