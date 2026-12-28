# Python 3.10+ Coding Agent

> **当前分支：`stage-7-acp-server`（第七阶段：标准 ACP v1 服务器与外部客户端双向接入）**
>
> 在 Stage 6（MCP stdio 客户端、SubAgent 委派与有界并发任务调度）的基础上，继续保持零新增第三方依赖（仅使用 `openai` / `anthropic` 官方 SDK 与 Python 标准库），新增标准 **ACP（Agent Client Protocol）v1** 双向 `stdio` JSON-RPC 2.0 服务器（`acp.py`），新增可取消的 `Agent.send(..., cancel_event=...)` 事务回滚能力，并通过 `--acp` 参数让 T3 Code、Zed 等任意支持 ACP 的外部 Coding Agent 客户端直接接入本 Agent（完整保留全部工具、沙箱、审批、Hook、插件、会话持久化、MCP 与 SubAgent 能力）。

## 分支渐进学习路线

1. **`stage-1-basic-loop`**：Stage 1 · Mini Agent 起步（单轮单协议工具调用）。
2. **`stage-2-multi-protocol`**：零依赖手写 `urllib` + SSE 生成器，看清 OpenAI Chat / Responses / Anthropic Messages 三种协议的底层报文。
3. **`stage-3-tools-approval`**：在零依赖基础上引入 6 个文件/Shell 工具、工作目录沙箱与人工权限审批。
4. **`stage-4-session-context`**：切换官方 `openai` / `anthropic` SDK，补齐超时重试、用量与 JSONL 审计、本地会话持久化、跨实例恢复与按轮次边界的上下文压缩。
5. **`stage-5-events-hooks`**：新增 `EventBus`、`HookRegistry` + 外部 `.agent/hooks.json` Shell Hook、`PluginManager` 与内置默认插件（`safety-guard`、`secret-redactor`）及可选事件追踪插件（`console-tracer`）。
6. **`stage-6-mcp-subagent`**：新增 `mcp.py`（`stdio` JSON-RPC 2.0 `McpStdioClient` + `McpManager` + `.agent/mcp.json`）与 `subagent.py`（`SubAgentRunner` + `TaskScheduler` + `SubAgentPlugin`）。
7. **`stage-7-acp-server`（当前分支）**：新增 `acp.py`（`AcpSession` + `AcpServer`）与 `--acp` CLI 模式，支持标准 ACP v1 双向 `stdio` JSON-RPC 2.0 协议、实时流式 `session/update`、双向 `session/request_permission` 权限弹窗、跨进程 `session/list` + `session/load` 历史回放以及即时 `session/cancel` 中断回滚。

## 与上一阶段（`stage-6-mcp-subagent`）的区别与强化点

| 维度 | 上一阶段（`stage-6-mcp-subagent`） | `stage-7-acp-server`（当前分支） |
| --- | --- | --- |
| 外部协议接入（ACP v1） | 仅支持本机终端单次提问与 REPL 交互 | 新增 `acp.py`（`AcpServer` + `AcpSession`）与 `--acp` 启动参数：完整实现标准 **ACP v1 over stdio JSON-RPC 2.0** 服务器，可被 T3 Code、Zed、ACP CLI 等外部客户端直接作为子进程拉起 |
| 双向并发通信与流式推送 | 单向终端 `print` 流式输出 | `session/prompt` 在独立工作线程执行，主读线程永不阻塞；通过写锁串行向 `stdout` 推送单行 JSON 帧（所有诊断日志严格写往 `stderr`），实时流式输出 `agent_message_chunk`、`tool_call`、`tool_call_update` |
| 远程交互式权限审批 | 依赖终端 `input()` 阻塞审批 | 将 `Approver` 桥接为 **Agent → Client 双向 `session/request_permission`** 请求：支持 `allow_once`、`allow_always`（会话内免重复弹窗）、`reject_once`；对拒绝、取消、未知 `optionId` 与超时严格执行 **fail-closed** 拒绝 |
| 轮次取消与事务安全 | 无显式运行中取消信号 | `Agent.send(question, on_text=None, cancel_event=None)` 新增 `TurnCancelledError` 与多检查点取消机制：收到 `session/cancel` 立即唤醒权限等待并返回 `stopReason: "cancelled"`，回滚未提交内存且不破坏 `SessionStore` 落盘快照 |
| 会话发现、加载与历史回放 | 仅通过 REPL `/sessions`、`/load` 访问 | 新增 `session/new`、`session/list`、`session/load`（跨进程恢复并自动以 `user_message_chunk` / `agent_message_chunk` 回放历史）与 `session/close`（清理会话级 `McpManager` 子进程） |
| 离线演示与测试覆盖 | Stage 6 MCP + SubAgent 离线演示 | 无参 `main.py` 保留完整 Stage 6 演示并追加 Stage 7 **真实 `os.pipe()` ACP 回环演示**；新增 `test_acp.py` 全覆盖握手、流式、双向审批、取消、跨实例恢复与 JSON-RPC 2.0 错误码 |

## 安装依赖与快速开始

以下命令都在 `python-agent/` 目录运行：

```sh
# 1. 创建虚拟环境并安装官方 SDK（零新增第三方依赖）
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt

# 2. Stage 7 离线演示（零 API Key：Stage 6 全链路 + Stage 7 真实 os.pipe() ACP v1 双向回环演示）
.venv/bin/python main.py

# 3. 启动 ACP v1 stdio 服务器（对接本机 Splash / Ollama / 云端模型）
.venv/bin/python main.py --acp --local chat --workspace /tmp/demo-ws
.venv/bin/python main.py --acp --local responses --workspace /tmp/demo-ws --trace-events
.venv/bin/python main.py --acp --local anthropic --workspace /tmp/demo-ws --audit-log /tmp/acp-audit.jsonl

# 4. 传统交互式 REPL 与单次提问仍 100% 保留
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --interactive
```

### Stage 7 新增 CLI 参数

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `--acp` | `False` | 启动标准 ACP v1 (`stdio` JSON-RPC 2.0) 服务器；`stdout` 仅输出合法 JSON-RPC 帧，所有状态与 `--trace-events` 日志严格输出至 `stderr` |

（完整保留 Stage 3 / 4 / 5 / 6 的 `--local`、`--base-url`、`--model`、`--workspace`、`--auto-approve`、`--timeout`、`--max-retries`、`--audit-log`、`--session-dir`、`--max-context-tokens`、`--hooks`、`--trace-events`、`--no-default-plugins`、`--mcp-config`、`--max-concurrency` 等全部参数。）

## ACP v1 协议方法与双向交互流程

### 支持的 JSON-RPC 2.0 方法表

| 方向 | 方法 | 说明 |
| --- | --- | --- |
| Client → Agent | `initialize` | 协商 `protocolVersion: 1`，返回 `agentInfo`（`python-agent@0.7.0`）与 `agentCapabilities`（`loadSession`、`embeddedContext`、`sessionCapabilities.list`） |
| Client → Agent | `session/new` | 按 `cwd` 创建独立会话与 `SessionStore`，自动连接工作区 `.agent/mcp.json` 与传入的 `mcpServers`，落盘初始记录并返回 `{"sessionId"}` |
| Client → Agent | `session/list` | 汇总磁盘 `SessionStore` 与活跃会话，返回 `{"sessions": [{"sessionId", "cwd", "title", "updatedAt"}]}` |
| Client → Agent | `session/load` | 加载已持久化 `SessionRecord` 到活跃会话，回放历史 `user_message_chunk` / `agent_message_chunk`，返回 `{"sessionId"}` |
| Client → Agent | `session/prompt` | 接收 `text` / `resource` 内容块（兼容纯字符串），在工作线程执行一轮对话并流式推送 `session/update`，返回 `{"stopReason": "end_turn" \| "cancelled" \| "max_turn_requests"}` |
| Client → Agent | `session/cancel` | 通知或请求：立即触发 `cancel_event` 并唤醒阻塞中的权限等待，事务回滚未提交状态 |
| Client → Agent | `session/close` | 移除活跃会话、取消在途轮次并关闭会话级 `McpManager` 子进程，返回 `{}` |
| Agent → Client | `session/update` | 实时单向通知：`agent_message_chunk`、`user_message_chunk`、`tool_call`（`pending`）、`tool_call_update`（`completed` / `failed`） |
| Agent → Client | `session/request_permission` | 双向请求：遇到 `write` / `exec` 工具时向客户端弹出审批选项（`allow_once` / `allow_always` / `reject_once`），默认 **fail-closed** |

标准 JSON-RPC 2.0 错误码：`-32700`（Parse error）、`-32600`（Invalid Request）、`-32601`（Method not found）、`-32602`（Invalid params）、`-32603`（Internal error）。

### 双向通信架构图

```text
  External Client (T3 Code / Zed / CLI)             python-agent --acp
  =====================================             ==================
        |                                                   |
        |--- 1. initialize (id=1) ------------------------->|  [Reader Loop Thread]
        |<--    result: protocolVersion=1, capabilities ----|
        |                                                   |
        |--- 2. session/new {cwd, mcpServers} (id=2) ------>|  创建 AcpSession + SessionStore + McpManager
        |<--    result: {sessionId} ------------------------|
        |                                                   |
        |--- 3. session/prompt {sessionId, prompt} (id=3) ->|  派发至 Worker Thread（主读线程保持畅通！）
        |<--    session/update (tool_call: pending) --------|     ├─ EventBus(tool_before)
        |<--    session/request_permission (id=1) ----------|     ├─ Approver 挂起等待 Condition
        |---    result: {outcome: selected, allow_once} --->|  Reader Loop 唤醒 Worker Thread
        |       (或发送 session/cancel 立即中断等待)         |
        |<--    session/update (tool_call_update) ----------|     ├─ 执行工具 + after_tool 脱敏
        |<--    session/update (agent_message_chunk ...) ---|     ├─ on_text 逐块推送流式文本
        |<--    result: {stopReason: "end_turn"} -----------|     └─ 事务提交并落盘 SessionStore
        |                                                   |
        |--- 4. session/close {sessionId} (id=4) ---------->|  关闭会话级 McpManager 子进程
        |<--    result: {} ---------------------------------|
```

## 外部客户端接入示例

### 1. Zed 编辑器（`settings.json`）

在 Zed 的 `settings.json` 中添加自定义 Agent Server：

```json
{
  "agent_servers": {
    "Python Coding Agent": {
      "command": "/ABSOLUTE/PATH/TO/python-agent/.venv/bin/python",
      "args": [
        "/ABSOLUTE/PATH/TO/python-agent/main.py",
        "--acp",
        "--local",
        "chat"
      ],
      "env": {
        "LOCAL_BASE_URL": "http://127.0.0.1:18354/v1",
        "LOCAL_MODEL": "local/qwen4"
      }
    }
  }
}
```

### 2. T3 Code / 通用 ACP 客户端配置

任何支持 stdio ACP v1 的客户端（如 T3 Code 自定义 ACP Provider）只需配置启动命令与参数：

- **Command**：`/ABSOLUTE/PATH/TO/python-agent/.venv/bin/python`
- **Args**：`["/ABSOLUTE/PATH/TO/python-agent/main.py", "--acp", "--local", "chat"]`
- **连接云端 Anthropic / OpenAI 时**：省略 `--local chat`，在客户端 `env` 中配置 `AGENT_PROTOCOL=anthropic`、`ANTHROPIC_MODEL`、`ANTHROPIC_API_KEY`（或 `OPENAI_MODEL` / `OPENAI_API_KEY`）。
- **受控自动化场景**：可追加 `--auto-approve` 跳过弹窗审批（`SafetyGuardPlugin` 安全护栏依然默认强制拦截高危命令与敏感文件写入）。

### 3. CLI 管道快速冒烟验证

```sh
printf '%s\n' \
  '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}' \
  '{"jsonrpc":"2.0","id":2,"method":"session/list","params":{}}' \
  | .venv/bin/python main.py --acp --local chat --workspace .
```

## 从 Java 对照阅读

`main.py` → `acp.py` → `agent.py` → `mcp.py` → `subagent.py` → `events.py` → `hooks.py` → `plugins.py` → `session.py` → `tools.py` → `client.py`

- **`acp.py`**：对应 Java 的 `AcpServer`（`BufferedReader` 主读循环 + `synchronized` 写锁 + `ConcurrentHashMap<Object, CompletableFuture<JsonNode>>` 待决响应表 + 独立工作线程执行 `session/prompt`）。Python 中使用 `threading.Lock`、`threading.Condition` 与 `threading.Thread` 直白实现，所有模型类（`AcpSession`、`AcpServer`）显式手写 `__init__`/`__repr__`/`__eq__`（无 `@dataclass` 魔法）。
- **`TurnCancelledError` + `threading.Event`**：对应 Java 的 `CancellationException` + `AtomicBoolean` 协作式取消标志；在每轮开始、每步推理前后、权限等待以及工具执行前后检查取消状态，配合 `Agent.send()` 原有的 `pending` 副本机制天然实现事务级回滚。

## 测试

```sh
# 零密钥全套单元测试（Stage 3 工具/审批 + SDK 回环 + Stage 4 会话/压缩 + Stage 5 事件/插件/Hook + Stage 6 MCP/SubAgent + Stage 7 ACP v1）
.venv/bin/python -m unittest -v

# 运行 Stage 7 离线演示（含 Stage 6 全链路 + Stage 7 ACP v1 os.pipe() 回环演示）
.venv/bin/python main.py

# 联调本机 Splash（或通过 LOCAL_BASE_URL / LOCAL_MODEL 指定的兼容本地服务）
SPLASH_TEST=1 .venv/bin/python -m unittest -v
```

测试套件包含 `test_agent.py`、`test_session.py`、`test_plugins_hooks.py`、`test_mcp_subagent.py` 与 `test_acp.py`。
