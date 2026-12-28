# TypeScript · Node.js 24+ Coding Agent

> **当前分支：`stage-7-acp-server`（第七阶段：标准 ACP v1 Server，接入外部 Coding Agent 客户端）**
>
> **分支演进路线**：`stage-1-basic-loop`（Mini Agent 起步） → `stage-2-multi-protocol`（手写 HTTP/SSE 多协议） → `stage-3-tools-approval`（文件/Shell 工具、工作区沙箱与权限审批） → `stage-4-session-context`（官方 SDK、可观测性/审计、Session 持久化与上下文压缩） → `stage-5-events-hooks`（生命周期事件总线、插件机制与 Hook） → `stage-6-mcp-subagent`（MCP `stdio` JSON-RPC 2.0 客户端、SubAgent 隔离委派与有界并发任务调度器） → `stage-7-acp-server`（标准 ACP v1 stdio JSON-RPC 2.0 服务端、双向权限审批、流式事件推送与实时取消）。

独立命令行示例，基于 **Node.js 24+** 原生 TypeScript 执行与官方 `openai` / `@anthropic-ai/sdk` SDK（零新增第三方依赖）。以下命令都在本模块目录运行。

> **运行环境与平台说明**：
> - 需要 **Node.js 24+**（利用原生 TypeScript 语法剥离直接执行 `.ts` 文件，遵循 `erasableSyntaxOnly: true`）。
> - `shell` 工具与外部 Shell Hook 底层通过 `sh -c` 执行命令，原生适用于 **macOS / Linux**；在 **Windows** 上请通过 **WSL** 或 **Git Bash** 运行。

## 与上一阶段（`stage-6-mcp-subagent`）的区别与强化点

- **Agent 实时取消与原子回滚（`agent.ts` / `session.ts`）**：
  - 导出 `TurnCancelledError`（取消异常）与 `MaxStepsError`（步数上限异常），`Agent.send(question, emit?, signal?)` 新增完全向后兼容的 `AbortSignal` 参数。
  - 在每次模型调用前/等待中、每次工具调用与权限审批前后实时检查 `signal?.aborted`；触发取消时立即终止当前回合，完整回滚未提交的内存历史、用量与压缩计数，**绝不污染磁盘上的 `SessionStore` 文件**。
  - `ApprovalRequest` 透传可选 `callId` 与 `signal`，`tool_after` 事件补充 `outputPreview`，`SessionRecord` 可选持久化 `cwd`，为 ACP 跨进程会话列表与恢复提供完整元数据。
- **零依赖标准 ACP v1 stdio JSON-RPC 2.0 服务端（`acp.ts`）**：
  - `AcpServer` 接受标准 `Readable` / `Writable` 流：生产 `--acp` 模式直连 `process.stdin` / `process.stdout`，单元测试与离线演示复用同一实现直连内存 `PassThrough` 管道。
  - **全双工非阻塞帧调度**：`node:readline` 行读取循环永不阻塞——客户端发回的 `session/request_permission` 响应帧直接唤醒挂起 Promise；`session/cancel` 通知同步触发 `AbortController.abort()`；`session/prompt` 异步推进并实时推送流式更新。
  - **严格协议通道隔离**：`stdout` 仅输出单行 JSON-RPC 2.0 帧（`JSON + '\n'`），所有状态日志与 `--trace-events` 诊断信息严格输出至 `stderr`。
  - **双向权限审批（fail-closed）**：将内部 `Approver` 桥接为 Agent → Client 的 `session/request_permission` 请求（支持 `allow_once` / `allow_always` / `reject_once`），与 `AbortSignal` 及超时定时器竞态；拒绝、取消、未知 `optionId`、超时或断流均严格返回 `deny`（除非显式开启 `--auto-approve`）。
  - **跨实例会话管理与历史回放**：支持 `session/new`（自动挂载 `.agent/mcp.json` 与请求中传入的 `mcpServers`）、`session/list`、`session/load`（通过 `user_message_chunk` / `agent_message_chunk` 顺序回放历史对话）与 `session/close`（清理会话并关闭会话级 `McpManager` 子进程）。
  - 完整实现标准 JSON-RPC 2.0 错误码：`-32700`（Parse error）、`-32600`（Invalid Request）、`-32601`（Method not found）、`-32602`（Invalid params）、`-32603`（Internal error）。
- **升级 CLI 与离线演示（`main.ts`）**：
  - 新增 `--acp` 命令行开关，完整兼容 `--local`、`--base-url`、`--model`、`--workspace`、`--session-dir`、`--mcp-config`、`--hooks`、`--max-concurrency`、`--auto-approve`、`--trace-events`、`--audit-log` 等全部既有参数。
  - 无参离线演示保留 Stage 6（MCP + 并发 SubAgent）全流程，并新增 **Stage 7 ACP v1 回环演示**（基于 `PassThrough` 管道跑通 `initialize` → `session/new` → `session/prompt` 流式分片 + 双向 `session/request_permission` → `session/list` → `session/load` → `session/close`）。
- **完整保留 Stage 3 / Stage 4 / Stage 5 / Stage 6 全部能力**：
  - 三协议官方 SDK、工作区沙箱、Session 原子持久化与上下文压缩、事件总线、`safety-guard` / `secret-redactor` / Shell Hooks、MCP stdio 客户端与 SubAgent 并发调度全部保留并无缝运行在 ACP 会话内。

## ACP v1 协议方法与流式事件总览

### Client → Agent 方法

| 方法 | 类型 | 说明 | 返回值 |
| --- | --- | --- | --- |
| `initialize` | Request | 协商协议版本 `1`，声明 `ts-agent@0.7.0` 元数据与 `loadSession` / `embeddedContext` / `session/list` 能力 | `{ protocolVersion: 1, agentInfo, agentCapabilities, authMethods: [] }` |
| `session/new` | Request | 校验 `cwd`（缺省回退默认工作区），创建隔离会话、挂载 MCP 与插件并落盘初始记录 | `{ sessionId }` |
| `session/list` | Request | 读取 `SessionStore` 与活跃会话，返回会话清单（支持按 `cwd` 过滤） | `{ sessions: [{ sessionId, cwd, title, updatedAt }] }` |
| `session/load` | Request | 从 `SessionStore` 恢复历史会话并回放 `user_message_chunk` / `agent_message_chunk` | `{ sessionId }` |
| `session/prompt` | Request | 接收 `text` / `resource` 内容块（兼容纯字符串），驱动 `Agent.send` 并流式推送更新 | `{ stopReason: 'end_turn' \| 'cancelled' \| 'max_turn_requests' }` |
| `session/cancel` | Notification / Request | 同步触发活跃会话 `AbortController`，立即打断在途审批与模型调用并回滚未提交状态 | 通知无回包；请求返回 `{}` |
| `session/close` | Request | 移除活跃会话并优雅关闭会话级 `McpManager` 子进程 | `{}` |

### Agent → Client 推送与双向请求

| 方法 | 类型 | 说明 |
| --- | --- | --- |
| `session/update` (`agent_message_chunk` / `user_message_chunk`) | Notification | 流式输出助手文本分片，或在 `session/load` 时回放历史消息 |
| `session/update` (`tool_call`) | Notification | 工具启动前推送 `toolCallId`、`name`、`title`、`kind`（`read`/`edit`/`execute`/`other`）、`status: 'pending'` 与 `rawInput` |
| `session/update` (`tool_call_update`) | Notification | 工具结束后推送 `status: 'completed' \| 'failed'` 与脱敏后的文本输出预览 |
| `session/request_permission` | Request | 写文件/执行命令等高风险工具触发双向审批，等待客户端返回 `allow_once` / `allow_always` / `reject_once` |

### 交互流程示意

```text
ACP Client (T3 Code / Zed / CLI)                       ts-agent (--acp over stdio)
  │                                                               │
  │──── initialize (id=1) ───────────────────────────────────────>│
  │<─── result { protocolVersion: 1, agentCapabilities } ──────────│
  │                                                               │
  │──── session/new { cwd, mcpServers? } (id=2) ─────────────────>│  创建会话 + 连接 MCP + 落盘
  │<─── result { sessionId } ────────────────────────────────────│
  │                                                               │
  │──── session/prompt { sessionId, prompt } (id=3) ─────────────>│  异步启动 Agent.send(..., signal)
  │<─── session/update (tool_call: write_file, pending) ─────────│
  │<─── session/request_permission (id=1, allow_once/always/rej) ─│  阻塞等待审批（不阻塞 readline！）
  │──── result { outcome: { outcome: 'selected', optionId } } ───>│  或发送 session/cancel 立即中断
  │<─── session/update (tool_call_update: completed) ────────────│
  │<─── session/update (agent_message_chunk: delta...) ──────────│
  │<─── result { stopReason: 'end_turn' } (id=3) ────────────────│
  │                                                               │
  │──── session/close { sessionId } (id=4) ──────────────────────>│  清理会话 & 关闭 MCP 子进程
  │<─── result {} (id=4) ────────────────────────────────────────│
```

## 安装依赖与快速开始

本分支沿用官方 `openai` 与 `@anthropic-ai/sdk` 依赖，零新增第三方包，首次运行前请安装依赖：

```sh
npm ci
# 或 npm install
```

### 1. 离线演示与传统 CLI / REPL 模式

```sh
# 离线演示：Stage 6（MCP + 2 路并发只读 SubAgent）+ Stage 7（PassThrough ACP v1 全流程回环演示）
node main.ts

# 本机 Splash 多轮对话
node main.ts --local chat --trace-events
```

### 2. 启动 ACP v1 Server（接入外部 Coding Agent 客户端）

```sh
# 连接本机 Splash 模型并以 ACP v1 stdio 服务端运行（stdout 仅输出 JSON-RPC 2.0 帧）
node main.ts --acp --local chat --workspace /path/to/your/project

# 连接云端 Anthropic / OpenAI 模型并以 ACP 模式运行
ANTHROPIC_API_KEY=sk-ant-... ANTHROPIC_MODEL=claude-sonnet-4-20250514 \
  node main.ts --acp --workspace /path/to/your/project

# 快速命令行烟雾测试（向 --acp 管道发送 initialize + session/new + session/close）
printf '%s\n' \
  '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}' \
  '{"jsonrpc":"2.0","id":2,"method":"session/new","params":{"cwd":"."}}' \
  | node main.ts --acp --local chat
```

### 3. 在 Zed / T3 Code 等 ACP 客户端中配置

#### Zed（`~/.config/zed/settings.json`）

```json
{
  "agent_servers": {
    "ts-agent": {
      "command": "node",
      "args": [
        "/absolute/path/to/mini-agent/ts-agent/main.ts",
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

#### T3 Code / 通用 ACP 客户端配置

在支持自定义 ACP Agent 的桌面或 CLI 客户端中，配置可执行命令与参数为：

- **Command**：`node`
- **Args**：`["/absolute/path/to/mini-agent/ts-agent/main.ts", "--acp", "--local", "chat"]`（或配合 `OPENAI_API_KEY` / `ANTHROPIC_API_KEY` 使用云端模型）
- **Transport**：`stdio`（换行分隔 JSON-RPC 2.0，`stderr` 用于日志查看）

> **提示**：如在受控沙箱或 CI 环境中希望免弹窗自动批准工具调用，可追加 `--auto-approve`；安全防护插件 `safety-guard`（拦截 `rm -rf /`、`.env` 等）与 `secret-redactor` 仍始终生效。

## 从 Java 对照阅读

`main.ts` → `acp.ts` → `agent.ts` → `mcp.ts` / `subagent.ts` → `events.ts` / `hooks.ts` / `plugins.ts` → `session.ts` / `context.ts` → `tools.ts` → `client.ts`

- **`acp.ts`**：`AcpServer`（类似 Java 中独立的 JSON-RPC 2.0 服务端，用 `node:readline` 非阻塞分发入站消息，用 `Map<string, PendingOutgoingRequest>` 类似 `ConcurrentHashMap<Integer, CompletableFuture<Object>>` 管理双向 `session/request_permission` 回调）。
- **`agent.ts`**：新增 `TurnCancelledError`、`MaxStepsError` 与 `Agent.send(..., signal?)` 的多点取消检查及 `raceWithAbort` 竞态辅助，保证取消时状态原子回滚。
- **`session.ts`**：`SessionRecord` 新增可选 `cwd` 字段，向后兼容旧版会话文件，支撑 `session/list` 与跨实例 `session/load`。
- **`main.ts`**：新增 `--acp` 入口与 Stage 7 `PassThrough` ACP 回环离线演示。
- **`mcp.ts` / `subagent.ts` / `events.ts` / `hooks.ts` / `plugins.ts` / `context.ts` / `tools.ts` / `client.ts`**：完整沿用 Stage 3~6 全部能力。

## 测试与检查

```sh
npm run check
node --test *.test.ts
node main.ts
SPLASH_TEST=1 node --test *.test.ts
```

- `npm run check`：执行严格 TypeScript 类型检查（`tsc --noEmit`，启用 `erasableSyntaxOnly: true`）。
- `node --test *.test.ts`：无需 API Key，完整覆盖 Stage 3~6 全部既有测试及 Stage 7 `acp.test.ts`（`initialize` 能力协商、`session/new` & `session/prompt` 流式更新与 `resource` 上下文、`max_turn_requests`、双向 `session/request_permission` 全分支与 fail-closed、`session/list` & 跨实例 `session/load` 回放与续聊、`session/cancel` 即时打断审批与原子回滚、`session/close`、JSON-RPC 标准错误码及 `--acp` CLI 解析）。
- `node main.ts`：无参运行 Stage 6 + Stage 7 ACP 回环离线演示。
- `SPLASH_TEST=1 node --test *.test.ts`：额外运行三个协议的本机联调（默认连 Splash）。
