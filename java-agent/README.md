# Java Coding Agent

> **当前分支：`stage-2-multi-protocol`（第二阶段：手写 HTTP/SSE 多协议与流式输出）**
>
> **与第一阶段的区别与强化点**：
> - 从单一 Anthropic 非流式客户端升级为同时支持 OpenAI Chat Completions、OpenAI Responses、Anthropic Messages 三种协议的强类型 DTO 与流式累加器。
> - 从单次 `send()` 升级为多轮内存会话历史，单轮异常或断流自动回滚未提交的上下文，新增 `/reset`、`/exit` 交互命令。
> - HTTP 传输层升级为 OkHttp 5.5.1 + `RetryPolicy` 指数退避重试，支持 SSE 逐帧输出与工具调用参数分片组装。
> - 后续进阶请查看分支 `stage-3-tools-approval`（文件/Shell 工具与权限审批）与 `prod-sdk`（官方 SDK 生产化实现）。

Java 25 + OkHttp 5.5.1（Maven 的 okhttp-jvm）+ Jackson。没有 AI 框架。三种客户端都支持普通 JSON、SSE 文本增量、工具调用和多轮对话。

## 直接使用本机 Splash

在模块目录执行。先用 `splash status` 确认服务状态，未启动时才需要 `splash qwen4`。本机预设使用 `http://127.0.0.1:18354/v1` 和 `local/qwen4`，不会读取云端密钥。

```sh
# 任选一条，进入交互式流式对话
mvn -q compile exec:java -Dexec.args="--local chat"
mvn -q compile exec:java -Dexec.args="--local responses"
mvn -q compile exec:java -Dexec.args="--local anthropic"
```

在 IDEA 里运行 `AgentContext.main` 时，Program arguments 填 `--local chat` 等即可。无参数仍运行第一阶段的离线演示，不会发出网络请求。

建议先后输入以下几行。第三句可以在断点观察前两轮消息和工具结果。

```text
记住项目代号 MANGO-725。只回复已记住。
项目代号是什么？请调用 command 工具查询 java_version 并回答完整版本。
刚才查到的版本是多少？不用再调用工具。
/reset
/exit
```

`/reset` 清空当前会话，`/exit` 或 EOF 退出。也可执行单个问题，回答后自动退出。添加 `--no-stream` 使用普通 JSON，添加 `--interactive` 则在单次回答后继续交互。

```sh
mvn -q compile exec:java -Dexec.args="--local responses --no-stream 请查询当前 Java 版本"
```

## 切换到其他模型服务

不带 `--local` 时，程序通过环境变量选择服务。密钥在 IDE 或进程环境中配置，不写进项目。仅使用可信端点，问题、历史、工具返回值（可能包括文件名）都会随请求发送。

| AGENT_PROTOCOL | 端点配置 | 模型和凭据 |
| --- | --- | --- |
| chat | OPENAI_BASE_URL 后拼接 /chat/completions | OPENAI_MODEL、OPENAI_API_KEY |
| responses | OPENAI_BASE_URL 后拼接 /responses | OPENAI_MODEL、OPENAI_API_KEY |
| anthropic（默认） | ANTHROPIC_MESSAGES_URL 为完整地址 | ANTHROPIC_MODEL、ANTHROPIC_API_KEY |

OpenAI 基地址默认 `https://api.openai.com/v1`，Anthropic 默认 `https://api.anthropic.com/v1/messages`。使用代理时确认它支持对应协议的流式响应及工具调用。

```sh
# 已在环境中设置模型名和密钥时
AGENT_PROTOCOL=chat mvn -q compile exec:java -Dexec.args="--interactive"
AGENT_PROTOCOL=responses mvn -q compile exec:java -Dexec.args="你好"
AGENT_PROTOCOL=anthropic mvn -q compile exec:java -Dexec.args="--interactive"
```

## Java 接口和建议断点

```java
var client = new OpenAiChatClient(URI.create("http://127.0.0.1:18354/v1/chat/completions"), null, "local/qwen4");
var agent = new Agent(client, List.of(new CommandTool()));
agent.send("我的项目代号是 MANGO-725", IO::print);
List<Message> history = agent.send("上轮的代号是什么？");
IO.println(((Message.AssistantMessage) history.getLast()).message());
agent.reset();
```

1. `Agent.send` 接收一个用户问题。带回调则流式显示文字，不传回调则整段返回。两种方式都返回成功后的完整历史。一个 Agent 实例服务一个串行会话，不跨进程保存。长对话会占用更多上下文，暂未压缩。
2. `AgentLoop.run` 是单个问题内部的模型与工具循环，最多 8 次模型调用。工具出错会回填错误，网络异常或响应不完整则不提交本轮历史。已输出的文字和外部工具的副作用无法撤回。
3. 在任一 Client 的 `buildRequest` 打断点，进入该协议的 `Request.from(model, messages, tools, stream)`，观察同一份历史如何变成请求对象。`HttpLlmClient.request` 负责 JSON 编解码、OkHttp 请求、连接关闭以及可恢复错误重试（默认由 `RetryPolicy.DEFAULT` 最多重试 5 次，针对网络异常、408/429/5xx 和尚未输出文本前的流中断做指数退避；400/401/403/404 及已输出部分流文本的中断直接失败）。
4. 普通响应从 `readReply` 进入 `Response.toAssistantMessage()`。流式响应从 `readStream` 进入 `SseReader.read`，再跟进当前请求的累积器。先在 `accept` 观察单帧，再在 `finish` 查看完整消息。只有可见文本增量会交给回调，工具都在整次响应完成后才执行。
5. `CommandTool` 仅允许 `list_files` 和 `java_version`，不运行任意 Shell。当前范围为纯文本和客户端函数工具，不包括图片、语音或供应商托管工具。

## 协议 DTO 阅读入口

从 `src/main/java/io/github/x03b5/agent/dto/` 下各协议的 `Request` 开始读。每个 record 的 JavaDoc 用 `@param` 说明字段用途、关联关系和出现条件。协议类顶部附官方链接。Java 的驼峰名通过 `@JsonProperty` 映射到线上键名，序列化时省略空值和空工具列表。

| 协议类 | 普通响应 | SSE 帧 | 关联工具结果 |
| --- | --- | --- | --- |
| ChatCompletions | Response → Choice → ChatMessage | Chunk → ChunkChoice → Delta | tool_call_id 引用 Call.id |
| Responses | Response → OutputItem | Event → response.completed | call_id 引用 FunctionCall.callId，区别于条目 id |
| AnthropicMessages | Response → Block | Event → Delta | tool_use_id 引用 ToolUse.id |

建议先运行 `ProtocolConversionTest.requestFactoriesTranslateOneHistoryIntoThreeWireFormats`。它把同一段含两次工具调用的历史传给三个工厂，单步调试时可以直接比较请求对象，无需 HTTP 服务或模型。Java 25 下，工厂用 `switch` 模式匹配和 record 解构分派 `sealed interface` 消息类型，由编译器保证分支穷尽，具体字段交给对应的子对象构造。必须跟随历史回传的推理信息保存在各协议私有的 `Replay` 实现里，不输出到终端。

`SseReader.next` 逐行读取，遇到空行后把单帧数据解析为协议 DTO。每次流式请求都创建独立的累积器，避免不同轮次共用半截工具参数。

- `ChatStreamAccumulator` 按工具调用的 `index` 拼接交错的参数片段，等待 `[DONE]`。
- `ResponsesStreamAccumulator` 从 `response.completed` 取得完整的 `output`，复用普通响应的转换逻辑。
- `AnthropicStreamAccumulator` 按内容块拼接 `partial_json`，等待 `message_stop`。下一次请求由 `AnthropicMessages.Request.from` 把同一轮的工具结果合并为一条 `user` 消息。

这里覆盖文本和客户端函数工具所用的协议字段。添加工具时，`AgentTool.inputSchema()` 返回 `ToolSchema`，properties 的键是工具自定义参数名。目前的标量属性定义支持类型、说明和字符串枚举。执行时的动态实参继续使用 JsonNode。新增协议能力时请同步更新对应 DTO 和 `ProtocolDtoTest`。

## 测试

```sh
mvn test                         # 模拟响应和本机回环 HTTP，不需要模型
mvn test -Dsplash=true           # 额外运行三种协议的真实 Qwen4 集成测试
```

真实集成测试会向本机 Splash 发送合成问题并调用只读工具。模型回答具有随机性。
