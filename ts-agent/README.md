# TypeScript · Node.js 24+ Coding Agent

> **当前分支：`stage-6-mcp-subagent`（第六阶段：MCP、SubAgent 与并发任务调度）**
>
> **分支演进路线**：`stage-1-basic-loop`（Mini Agent 起步） → `stage-2-multi-protocol`（手写 HTTP/SSE 多协议） → `stage-3-tools-approval`（文件/Shell 工具、工作区沙箱与权限审批） → `stage-4-session-context`（官方 SDK、可观测性/审计、Session 持久化与上下文压缩） → `stage-5-events-hooks`（生命周期事件总线、插件机制与 Hook） → `stage-6-mcp-subagent`（MCP `stdio` JSON-RPC 2.0 客户端、SubAgent 隔离委派与有界并发任务调度器）。

独立命令行示例，基于 **Node.js 24+** 原生 TypeScript 执行与官方 `openai` / `@anthropic-ai/sdk` SDK（零新增第三方依赖）。以下命令都在本模块目录运行。

> **运行环境与平台说明**：
> - 需要 **Node.js 24+**（利用原生 TypeScript 语法剥离直接执行 `.ts` 文件，遵循 `erasableSyntaxOnly: true`）。
> - `shell` 工具与外部 Shell Hook 底层通过 `sh -c` 执行命令，原生适用于 **macOS / Linux**；在 **Windows** 上请通过 **WSL** 或 **Git Bash** 运行。

## 与上一阶段（`stage-5-events-hooks`）的区别与强化点

- **零依赖 MCP `stdio` JSON-RPC 2.0 客户端与管理器（`mcp.ts`）**：
  - 自动加载 `<workspaceRoot>/.agent/mcp.json`（存在即连），或通过 `--mcp-config <file>` 显式指定标准 `{ "mcpServers": { ... } }` 配置。
  - `McpStdioClient` 通过 `node:child_process.spawn` 启动外部 MCP Server 子进程，完整实现换行分隔的 **JSON-RPC 2.0 over stdio** 协议：`initialize`（`protocolVersion: '2024-11-05'`、`clientInfo: { name: 'ts-agent', version: '0.6.0' }`）→ `notifications/initialized` → `tools/list` → `tools/call`。
  - 支持按整数 `id` 关联并发异步请求、单请求超时控制、自动忽略 stderr 日志与服务端通知、进程异常退出即时拒绝 pending Promise，并在退出时通过 `close()` / `closeAll()` 优雅清理全部子进程。
  - `McpManager` 将发现的远程工具以 **`mcp__<serverName>__<toolName>`** 命名空间自动注册到 `PluginManager`：若工具标注 `readOnlyHint === true` 则归类为 `read_only`，否则归类为 `exec`，天然复用 Stage 5/3 的 `beforeTool` Hook、权限审批、`secret-redactor` 脱敏、`EventBus`、JSONL 审计日志及全部三种官方 SDK 协议！
- **SubAgent 隔离委派与有界并发任务调度器（`subagent.ts` / `events.ts` / `agent.ts` / `client.ts`）**：
  - 新增两类统一生命周期事件：`subagent_start`、`subagent_end`。
  - `SubAgentRunner` 为每个子任务创建**独立上下文的子 `Agent`**，支持 `research` / `reviewer` / `implementer` 三种角色提示词，有界步数（默认 `6`，上限 `8`），共享父级 `EventBus` 与 `HookRegistry`。
  - **强制递归深度防护**：子 Agent 永不持有 `delegate_task` 或 `run_parallel_tasks`（工具清单与执行层双重拦截）。
  - **最小权限默认边界**：默认 `allowWrite = false`，子 Agent 仅允许使用 3 个只读工作区工具（`runtime_version`、`list_files`、`read_file`）；仅在显式开启 `allowWrite = true` 时开放全部 6 个工作区工具并沿用父级审批器（无审批器时 fail-closed）。
  - **父子 Token 自动汇总**：子 Agent 结束后自动通过 `agent.recordExternalUsage(usage, durationMs)` 将请求数、Token 与耗时汇总到父会话统计。
  - `TaskScheduler` 提供有界并发异步 Worker Pool（默认并发 `3`，上限 `5`，支持 `--max-concurrency <n>`）：`runParallel(tasks, maxConcurrency?)` 严格**保持输入顺序**、**隔离单个子任务失败**（不影响兄弟任务），并记录近期运行历史供 `/tasks` 查询。
  - 通过内置插件 `subagent-orchestrator`（`createSubAgentPlugin`）注册 `delegate_task` 与 `run_parallel_tasks` 两个工具，自动透传至 OpenAI Chat / Responses / Anthropic 三种协议。
- **升级 CLI、REPL 与离线演示（`main.ts`）**：
  - 新增 `--mcp-config <file>` 与 `--max-concurrency <n>` 参数，新增 `/mcp` 与 `/tasks [n]` REPL 命令，退出时在 `finally` 中自动关闭所有 MCP 子进程。
  - 无参离线演示启动临时 Node.js Mock MCP stdio 服务器（零额外依赖）→ 真实完成 JSON-RPC 2.0 `initialize` + `tools/list` + `mcp__demo__word_count` 调用 → 通过 `run_parallel_tasks` 并发派发 2 个只读子 Agent 协作分析临时工作区 → 展示 `/mcp`、`/tasks`、`/plugins`、汇总后的 `/usage` 与含 `subagent_start`/`subagent_end` 的事件时间线。
- **完整保留 Stage 3 / Stage 4 / Stage 5 全部能力**：
  - 官方 `openai` / `@anthropic-ai/sdk` SDK、三协议适配、工作区沙箱与权限审批、Session 原子持久化与上下文压缩、事件总线、`safety-guard` / `secret-redactor` / 外部声明式 Shell Hooks 全部保留并兼容。

## 安装依赖与快速开始

本分支沿用官方 `openai` 与 `@anthropic-ai/sdk` 依赖，零新增第三方包，首次运行前请安装依赖：

```sh
npm ci
# 或 npm install
```

运行示例：

```sh
# 离线演示：真实 stdio MCP 握手与工具调用 -> 2 路并发只读 SubAgent -> /mcp /tasks /plugins /usage /events
node main.ts

# 本机 Splash 多轮对话（自动加载工作区 .agent/mcp.json 与 .agent/hooks.json）
node main.ts --local chat --trace-events
node main.ts --local responses --trace-events
node main.ts --local anthropic --trace-events

# 显式指定 MCP 配置文件与 SubAgent 最大并发数（1~5）
node main.ts --local chat --mcp-config ./.agent/mcp.json --max-concurrency 4

# 结合会话恢复、上下文预算与 JSONL 审计日志
node main.ts --local chat --session sprint-1 --max-context-tokens 16000 --audit-log ./audit.jsonl
```

交互模式下支持的 REPL 命令：
- `/mcp`：查看已连接的 MCP 服务器状态及发现的 `mcp__<server>__<tool>` 工具与风险等级。
- `/tasks [n]`：查看近期 SubAgent 与并发调度任务记录（角色、状态、模式、耗时与 Token）。
- `/plugins`：查看已加载插件清单（含 `safety-guard`、`secret-redactor`、`subagent-orchestrator`、`mcp:*` 与外部 Shell Hook 状态）。
- `/events [n]`：查看环形缓冲区中最近的生命周期事件时间线（含 `subagent_start` / `subagent_end`）。
- `/usage`：查看当前 `sessionId`、累计请求数、Token 用量（含 SubAgent 汇总）、耗时、上下文估算与压缩次数。
- `/compact`：手动压缩较早回合的上下文。
- `/save` / `/load <id>` / `/sessions` / `/reset` / `/exit`：会话持久化与控制命令。

## MCP 配置文件示例（`.agent/mcp.json`）

在工作区根目录放置 `.agent/mcp.json` 即可自动连接（也可通过 `--mcp-config <file>` 指定其他路径）：

```json
{
  "mcpServers": {
    "demo": {
      "command": "node",
      "args": ["./scripts/my-mcp-server.mjs"],
      "env": {
        "LOG_LEVEL": "info"
      },
      "timeout_seconds": 15
    }
  }
}
```

接入机制：
1. 启动时按配置拉起子进程，通过 `stdin`/`stdout` 完成 JSON-RPC 2.0 `initialize` 与 `notifications/initialized` 握手。
2. 调用 `tools/list` 发现工具，并统一注册为 `mcp__<serverName>__<toolName>`。
3. 带有 `annotations.readOnlyHint: true` 的工具标记为 `read_only`（自动放行）；其余 MCP 工具默认标记为 `exec`（需审批），所有输出均经过 `afterTool` Hook（如 `secret-redactor` 脱敏）与 JSONL 审计。

## SubAgent 与并发调度架构

```text
Parent Agent (完整工具 + MCP + delegate_task / run_parallel_tasks)
  │
  ├── delegate_task(task, role, allow_write?, max_steps?)
  │     └── SubAgentRunner -> 隔离 Child Agent (fresh history, maxSteps <= 8)
  │            ├── allow_write=false (默认): 仅 runtime_version / list_files / read_file
  │            ├── allow_write=true: 6 个工作区工具 + 沿用父级 approver (无则 fail-closed)
  │            ├── 递归防护: 永不注册 delegate_task / run_parallel_tasks
  │            └── 共享 EventBus (subagent_start/end) + HookRegistry + Token 汇总到父 SessionUsage
  │
  └── run_parallel_tasks(tasks[], max_concurrency?)
        └── TaskScheduler (有界 Worker Pool, 默认 3, 上限 5)
               └── 并发执行 -> 严格保持输入顺序 -> 隔离单任务异常 -> 写入 /tasks 历史
```

## Splash 与自行替换本地模型

`--local` 默认使用本机 **Splash** 预设（`http://127.0.0.1:18354/v1`、`local/qwen4`、密钥 `local`），与云端密钥（`OPENAI_API_KEY` / `ANTHROPIC_API_KEY`）严格隔离。配置优先级：

> **CLI 参数（`--base-url` / `--model`） > 环境变量（`LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY`） > 默认值（Splash）**

```sh
# Ollama / LM Studio / vLLM 示例
node main.ts --local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5:14b "列出当前目录文件"
LOCAL_BASE_URL=http://127.0.0.1:1234/v1 LOCAL_MODEL=qwen2.5-coder-7b-instruct node main.ts --local chat
```

## 从 Java 对照阅读

`main.ts` → `agent.ts` → `mcp.ts` / `subagent.ts` → `events.ts` / `hooks.ts` / `plugins.ts` → `session.ts` / `context.ts` → `tools.ts` → `client.ts`

- **`mcp.ts`**：`McpStdioClient`（类似 Java `ProcessBuilder` + 行缓冲 JSON-RPC 2.0 异步 `CompletableFuture` 映射表）与 `McpManager`（连接管理与 `PluginManager` 自动注册）。
- **`subagent.ts`**：`SubAgentRunner`（隔离的子 `Agent` 执行器，含递归防护与 Token 汇总）、`TaskScheduler`（类似固定大小 `ExecutorService` 的有界并发 Worker Pool）与 `createSubAgentPlugin`。
- **`events.ts`**：新增 `subagent_start`、`subagent_end` 事件类型及格式化逻辑。
- **`agent.ts`**：新增 `maxSteps`、`allowedTools` 工具白名单防护与 `recordExternalUsage()` 外部 Token 汇总接口。
- **`client.ts`**：三协议官方 SDK 客户端支持自定义 `systemPrompt` 与动态 `getTools`，服务主 Agent 与各角色子 Agent。
- **`hooks.ts` / `plugins.ts` / `session.ts` / `context.ts` / `tools.ts`**：完整沿用 Stage 3~5 的沙箱工具、会话持久化、上下文压缩、事件插件与声明式 Shell Hooks。
- **`main.ts`**：CLI 参数解析（含 `--mcp-config`、`--max-concurrency`）、REPL（含 `/mcp`、`/tasks`）、退出清理（`mcpManager.closeAll()`）与 Stage 6 离线演示。

## 工具清单与默认边界

| 工具名 | 风险级别 | 默认策略 | 说明 |
| --- | --- | --- | --- |
| `runtime_version` / `list_files` / `read_file` | `read_only` | 自动放行 | 只读工作区工具（默认也是只读 SubAgent 可用的全部工具） |
| `write_file` / `edit_file` / `shell` | `write` / `exec` | 需审批（受 `safety-guard` 约束） | 工作区写入与命令执行；子 Agent 仅在 `allow_write=true` 时可见 |
| `delegate_task` / `run_parallel_tasks` | `read_only`（编排） | 仅父 Agent 可见 | 委派单个或有界并发子 Agent；子 Agent 内部禁止递归调用 |
| `mcp__<server>__<tool>` | `read_only` 或 `exec` | 依据 `readOnlyHint` 自动分级 | 通过 MCP stdio 发现并自动挂载至全部三种协议，经 Hook/脱敏/审计 |

## 测试与检查

```sh
npm run check
node --test *.test.ts
node main.ts
SPLASH_TEST=1 node --test *.test.ts
```

- `npm run check`：执行严格 TypeScript 类型检查（`tsc --noEmit`，启用 `erasableSyntaxOnly: true`）。
- `node --test *.test.ts`：无需 API Key，完整覆盖 Stage 3~5 全部既有测试及 Stage 6 `mcp_subagent.test.ts`（真实 stdio MCP 握手/发现/调用/超时/崩溃/审批/脱敏/三协议透传、SubAgent 隔离/只读限制/递归防护/Token 汇总/事件、`TaskScheduler` 并发峰值/保序/故障隔离与 CLI 解析）。
- `node main.ts`：无参启动 Stage 6 离线演示。
- `SPLASH_TEST=1 node --test *.test.ts`：额外运行三个协议的本机联调（默认连 Splash）。
