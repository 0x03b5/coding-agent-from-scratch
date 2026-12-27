# Java Coding Agent

> **当前分支：`stage-1-basic-loop`（Stage 1 · Mini Agent 起步：最小单轮 Agent Loop 与基础工具调用）**
>
> 本分支是学习整个 `coding-agent-from-scratch` 系列的起点：只保留最核心的「模型调用 → 工具执行 → 结果回填 → 最终回答」闭环，不引入多协议、SSE 流式、多轮会话、权限审批或任何外部 HTTP/AI 框架，方便在 10 分钟内读完并单步断点调试每一行代码。

## 四阶段学习演进路径

| 分支 | 核心主题 | 关键技术 |
| --- | --- | --- |
| **`stage-1-basic-loop`（当前）** | 理解最小单轮 Agent Loop 与 Tool Calling 闭环 | JDK 内置 `HttpClient` + Jackson，单协议（Anthropic 非流式），受控只读 `CommandTool` |
| `stage-2-multi-protocol` | 理解三大协议格式差异、SSE 逐帧流式解析与多轮会话管理 | OkHttp + 手写 `SseReader` + 三协议强类型 DTO + `RetryPolicy` |
| `stage-3-tools-approval` | 理解 Coding Agent 的文件/Shell 工具、工作目录沙箱与风险分级审批 | 6 个统一工具 + `Workspace` 沙箱 + `ToolApprover`（`[y]/[a]/[n]`） |
| `prod-sdk` | 面向生产环境的官方 SDK 迁移、Token/延迟统计与审计日志 | 官方 `openai-java` + `anthropic-java` SDK + `/usage` + JSONL 审计 |

## 本阶段包含内容

- **零 AI 框架、零厂商 SDK、零 OkHttp**：仅依赖 JDK 25 内置 `java.net.http.HttpClient` + `jackson-databind`。
- **最小核心结构**（仅 8 个源码文件）：
  - `Message`：`sealed interface` + `record` 定义 `SystemMessage`、`UserMessage`、`AssistantMessage`、`ToolCall`、`ToolResult`、`ToolResults`。
  - `LlmClient`：单一方法 `chat(messages, tools)` 的函数式接口（非流式）。
  - `AgentLoop`：核心循环（`MAX_STEPS = 8`），负责模型调用、工具分派与错误回填。
  - `Agent`：单轮调用入口 `send(input)`，每次调用从全新 `[SYSTEM, UserMessage]` 开始。
  - `AnthropicClient`：直接组装 Anthropic `/v1/messages` JSON 请求并校验 `stop_reason`。
  - `tools/AgentTool` 与 `tools/CommandTool`：受控只读工具，仅支持 `list_files` 和 `java_version`，不开放任意 Shell。
  - `AgentContext`：支持无参数离线演示、`--local <问题>` 本机 Splash 联调及环境变量配置的云端单次问答。

## 离线演示（无需 API Key）

无参数直接运行，使用脚本模拟模型发出 `list_files` 工具调用，由本机真实执行 `CommandTool` 并打印完整消息轨迹：

```sh
mvn -q compile exec:java
```

## 单次真实问答

### 1. 本机 Splash（免密钥）

先用 `splash status` 确认服务已启动（默认 `http://127.0.0.1:18354/v1/messages`，模型 `local/qwen4`）：

```sh
mvn -q compile exec:java -Dexec.args="--local 请查询当前 Java 版本并列出当前目录文件"
```

### 2. 云端或代理 Anthropic 服务

通过环境变量提供凭据（禁止写入代码）：

```sh
ANTHROPIC_API_KEY=your-key \
ANTHROPIC_MODEL=claude-sonnet-4-20250514 \
mvn -q compile exec:java -Dexec.args="当前目录有哪些文件？"
```

可选设置 `ANTHROPIC_MESSAGES_URL`（默认 `https://api.anthropic.com/v1/messages`）。

## 建议 IDE 断点路径

1. 在 `AgentContext.main` 启动无参数离线演示，先不碰网络即可完整走通循环。
2. 在 `AgentLoop.run` 打断点：观察第 1 步模型返回 `ToolCall`、第 2 步 `execute(call)` 生成 `ToolResult` 并追加为 `ToolResults`、第 3 步把带工具结果的历史再次发给模型并拿到最终 `AssistantMessage`。
3. 在 `AnthropicClient.buildRequestBody` 与 `parseResponse` 打断点：对照查看内部 `Message` 如何映射为 Anthropic Messages API 的 `tool_use` / `tool_result` JSON 结构。

## 测试

```sh
mvn test
```

- `AgentLoopTest`：验证直接回答、单轮上下文隔离、未知工具/非法参数回填纠错、`MAX_STEPS = 8` 保护以及模型异常透传。
- `AnthropicClientTest`：使用本机回环 `HttpServer` 验证多工具调用、第二轮 `tool_use_id` 对齐与 `is_error` 标记，以及拦截未完成的 `max_tokens` 响应。

## 下一阶段预告（`stage-2-multi-protocol`）

完成本阶段后，可切换到 `stage-2-multi-protocol` 学习：
- 同时适配 OpenAI Chat Completions、OpenAI Responses、Anthropic Messages 三种协议的强类型 DTO；
- 手写 `SseReader` 与三套流式累加器，实现逐字流式输出与工具参数分片拼接；
- 多轮内存会话历史、异常回滚、交互式 REPL（`/reset`、`/exit`）与指数退避重试策略。
