# Java Coding Agent

> **当前分支：`stage-3-tools-approval`（第三阶段：文件与 Shell 工具、工作目录沙箱与权限审批）**
>
> **与上一阶段（`stage-2-multi-protocol`）的区别与强化点**：
> - **6 个统一内置工具**：将原有的单一只读 `CommandTool` 拆分为 `runtime_version`、`list_files`、`read_file`、`write_file`、`edit_file`、`shell`（由 `DefaultTools.create(...)` 统一组装）。
> - **工作目录沙箱（`Workspace`）**：所有文件与命令工具均绑定至规范化后的 `workspaceRoot`，严格拦截 `..` 路径穿越、目录外绝对路径以及指向目录外的符号链接（含新建文件时的祖先链接与悬空链接）。
> - **工具风险分级与权限审批机制**：引入 `ToolRisk`（`READ_ONLY` / `WRITE` / `EXEC`）、`ApprovalRequest`、`ApprovalDecision`（`ALLOW_ONCE` / `ALLOW_SESSION` / `DENY`）与 `ToolApprover`。只读工具自动放行，写入与 Shell 工具默认 fail-closed，拒绝后以 `ToolResult(error=true)` 回填给模型优雅继续；`ALLOW_SESSION` 在 `/reset` 或 `Agent.reset()` 时自动清空。
> - **循环步数与 CLI 增强**：`AgentLoop.MAX_STEPS` 从 `8` 提升至 `12`；CLI 新增 `--workspace <dir>` 与 `--auto-approve` 选项；无参数离线演示升级为在临时目录内完整演练只读自动放行、写入审批通过与编辑审批拒绝。
> - 后续进阶请查看分支 `prod-sdk`（官方 SDK 生产化实现）。

Java 25 + OkHttp 5.5.1（Maven 的 `okhttp-jvm`）+ Jackson。无任何 AI 框架或模型厂商 SDK。三种协议客户端（OpenAI Chat Completions、OpenAI Responses、Anthropic Messages）均支持普通 JSON、SSE 流式输出、工具调用、权限审批与多轮对话。

## 内置工具一览

| 工具名 | 风险级别 | 默认审批行为 | 功能与边界 |
| --- | --- | --- | --- |
| `runtime_version` | `READ_ONLY` | 自动放行 | 返回当前 `Runtime.version()`（不接受任何参数） |
| `list_files` | `READ_ONLY` | 自动放行 | 列出工作目录内指定子目录（默认 `.`）的非隐藏条目，按字典序最多 50 项，目录追加 `/` |
| `read_file` | `READ_ONLY` | 自动放行 | 按行号（`1: ...`）读取 UTF-8 文本，支持 `offset`（默认 1）、`limit`（默认 200），单次上限 16KB |
| `write_file` | `WRITE` | 需要审批 | 在工作目录内创建或覆盖 UTF-8 文本文件（自动创建父目录），返回字节与行数摘要 |
| `edit_file` | `WRITE` | 需要审批 | 精确替换唯一匹配片段（`old_text` 非空；0 匹配或多重匹配直接报错） |
| `shell` | `EXEC` | 需要审批 | 在 `workspaceRoot` 内通过 `/bin/sh -c` 执行命令，`timeout_seconds` 默认 15（上限 60），超时强杀，合并 stdout/stderr 截断至 8KB |

## 离线演示（无需 API Key）

无参数直接运行，会在系统临时目录内执行完整第三阶段演示（自动清理临时目录），依次展示只读工具自动放行（`list_files` / `read_file`）、审批通过的 `write_file`、以及被拒绝的 `edit_file` 如何将拒绝原因回填给模型：

```sh
mvn -q compile exec:java
```

## 直接使用本机 Splash

在模块目录执行。先用 `splash status` 确认服务状态，未启动时才需要 `splash qwen4`。本机预设使用 `http://127.0.0.1:18354/v1` 和 `local/qwen4`，不会读取云端密钥。

```sh
# 任选一条，进入交互式流式对话（默认当前目录为工作目录，高风险工具交互审批）
mvn -q compile exec:java -Dexec.args="--local chat"
mvn -q compile exec:java -Dexec.args="--local responses"
mvn -q compile exec:java -Dexec.args="--local anthropic"

# 指定独立工作目录（沙箱限制在该目录内）
mvn -q compile exec:java -Dexec.args="--local chat --workspace /tmp/demo-ws"

# 在受控环境中跳过交互审批（谨慎使用）
mvn -q compile exec:java -Dexec.args="--local chat --workspace /tmp/demo-ws --auto-approve"
```

在 IDEA 里运行 `AgentContext.main` 时，Program arguments 填 `--local chat --workspace /tmp/demo-ws` 等即可。

### 权限审批交互示例

当模型请求调用 `write_file`、`edit_file` 或 `shell` 时，终端会暂停执行并提示：

```text
需要审批工具调用：[WRITE] write_file
操作摘要：写入文件 notes.txt（18 字节，1 行）
[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n):
```

- 输入 `y`（或 `yes`）：仅允许本次调用。
- 输入 `a`（或 `always`）：本会话内后续同名工具自动放行，直到执行 `/reset` 或退出。
- 直接回车或输入 `n`：拒绝执行，不产生副作用，并将拒绝结果回填给模型以便调整方案。

`/reset` 同时清空对话历史与本会话已记住的工具授权，`/exit` 或 EOF 退出。也可执行单个问题，回答后自动退出；添加 `--no-stream` 使用普通 JSON，添加 `--interactive` 在单次回答后继续交互：

```sh
mvn -q compile exec:java -Dexec.args="--local responses --no-stream 请查询当前 Java 版本"
```

## 切换到其他模型服务

不带 `--local` 时，程序通过环境变量选择服务。密钥在 IDE 或进程环境中配置，不写进项目。仅使用可信端点，问题、历史、文件内容和工具返回值都会随请求发送。

| AGENT_PROTOCOL | 端点配置 | 模型和凭据 |
| --- | --- | --- |
| chat | OPENAI_BASE_URL 后拼接 `/chat/completions` | OPENAI_MODEL、OPENAI_API_KEY |
| responses | OPENAI_BASE_URL 后拼接 `/responses` | OPENAI_MODEL、OPENAI_API_KEY |
| anthropic（默认） | ANTHROPIC_MESSAGES_URL 为完整地址 | ANTHROPIC_MODEL、ANTHROPIC_API_KEY |

OpenAI 基地址默认 `https://api.openai.com/v1`，Anthropic 默认 `https://api.anthropic.com/v1/messages`。

```sh
AGENT_PROTOCOL=chat mvn -q compile exec:java -Dexec.args="--interactive --workspace ."
AGENT_PROTOCOL=responses mvn -q compile exec:java -Dexec.args="列出当前目录的文件"
AGENT_PROTOCOL=anthropic mvn -q compile exec:java -Dexec.args="--interactive"
```

## Java 接口和建议断点

```java
var client = new OpenAiChatClient(URI.create("http://127.0.0.1:18354/v1/chat/completions"), null, "local/qwen4");
var tools = DefaultTools.create(Path.of("."));
ToolApprover approver = req -> req.risk() == ToolRisk.WRITE ? ApprovalDecision.ALLOW_ONCE : ApprovalDecision.DENY;

var agent = new Agent(client, tools, approver);
agent.send("查看 README.md 前 20 行", IO::print);
List<Message> history = agent.send("刚才的文件讲了什么？");
IO.println(((Message.AssistantMessage) history.getLast()).message());
agent.reset(); // 同时清空历史与本会话记住的工具授权
```

1. `Agent` 构造器支持 `new Agent(client, tools)`（默认 `ToolApprover.DENY_ALL`，即 fail-closed 拒绝所有非只读工具）与 `new Agent(client, tools, approver)`。
2. `AgentLoop.run` 是单个问题内部的模型与工具循环，最多 `12` 次模型调用（`AgentLoop.MAX_STEPS`）。在 `AgentLoop.execute` 打断点可以观察风险检查、会话白名单命中、`ToolApprover` 回调以及拒绝结果回填的完整链路。
3. 在 `Workspace.resolve` 打断点可以观察相对路径解析、规范化与符号链接逃逸拦截逻辑。
4. 在任一 Client 的 `buildRequest` 打断点，进入该协议的 `Request.from(model, messages, tools, stream)`，观察同一份历史与 6 个工具 Schema 如何映射为三种线上协议格式。`HttpLlmClient.request` 负责 JSON 编解码、OkHttp 请求与 `RetryPolicy.DEFAULT`（最多 5 次指数退避重试）。
5. 普通响应从 `readReply` 进入 `Response.toAssistantMessage()`；流式响应从 `readStream` 进入 `SseReader.read` 与对应协议的 `StreamAccumulator`，工具都在整次响应完成后才进入审批与执行阶段。

## 协议 DTO 阅读入口

从 `src/main/java/io/github/x03b5/agent/dto/` 下各协议的 `Request` 开始读：

| 协议类 | 普通响应 | SSE 帧 | 关联工具结果 |
| --- | --- | --- | --- |
| `ChatCompletions` | `Response → Choice → ChatMessage` | `Chunk → ChunkChoice → Delta` | `tool_call_id` 引用 `Call.id` |
| `Responses` | `Response → OutputItem` | `Event → response.completed` | `call_id` 引用 `FunctionCall.callId` |
| `AnthropicMessages` | `Response → Block` | `Event → Delta` | `tool_use_id` 引用 `ToolUse.id` |

## 测试

```sh
mvn test                         # 单元测试（工具、沙箱、审批、协议转换、流式解析、重试），无需 API Key
mvn -q compile exec:java         # 第三阶段离线演示（临时目录内执行，自动清理）
mvn test -Dsplash=true           # 额外运行三种协议的真实本机 Qwen4 集成测试
```

测试类说明：
- `ToolsTest`：覆盖 6 个工具、`Workspace` 路径穿越/绝对路径/符号链接逃逸拦截、`edit_file` 0 匹配与多重匹配错误、`shell` 超时强杀与 8KB 截断。
- `ApprovalTest`：覆盖只读免审、默认 fail-closed、`ALLOW_ONCE`、`ALLOW_SESSION`（含 `reset()` 清空）与 `DENY` 拒绝无副作用。
- `AgentLoopTest`、`AnthropicClientTest`、`ProtocolConversionTest`、`ProtocolDtoTest`、`StreamTest`、`HttpRetryTest`：覆盖循环步数、协议序列化、SSE 流式累加与 HTTP 重试策略。
