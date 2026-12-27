# TypeScript · Node.js 24+ Coding Agent

> **当前分支：`stage-5-events-hooks`（第五阶段：事件总线、插件机制与 Hook）**
>
> **分支演进路线**：`stage-1-basic-loop`（Mini Agent 起步） → `stage-2-multi-protocol`（手写 HTTP/SSE 多协议） → `stage-3-tools-approval`（文件/Shell 工具、工作区沙箱与权限审批） → `stage-4-session-context`（官方 SDK、可观测性/审计、Session 持久化与上下文压缩） → `stage-5-events-hooks`（生命周期事件总线、插件机制、内置安全/脱敏插件与外部声明式 Shell Hook）。

独立命令行示例，基于 **Node.js 24+** 原生 TypeScript 执行与官方 `openai` / `@anthropic-ai/sdk` SDK（零新增第三方依赖）。以下命令都在本模块目录运行。

> **运行环境与平台说明**：
> - 需要 **Node.js 24+**（利用原生 TypeScript 语法剥离直接执行 `.ts` 文件，遵循 `erasableSyntaxOnly: true`）。
> - `shell` 工具与外部 Shell Hook 底层通过 `sh -c` 执行命令，原生适用于 **macOS / Linux**；在 **Windows** 上请通过 **WSL** 或 **Git Bash** 运行。

## 与上一阶段（`stage-4-session-context`）的区别与强化点

- **强类型生命周期事件总线（`events.ts`）**：
  - 定义 7 类核心生命周期事件：`turn_start`、`llm_request`、`llm_response`、`tool_before`、`tool_after`、`compaction`、`turn_end`。
  - `EventBus` 采用同步发布/订阅（`subscribe(listener) => unsubscribe`），内置 **50 条固定容量环形缓冲区**（`recentEvents(limit?)`），并对监听者实行**错误隔离**——即使某个插件的订阅回调抛出异常，也绝不会中断 `Agent.send()` 主循环。
- **前置/后置 Hook 管道与外部声明式 Shell Hooks（`hooks.ts` / `agent.ts`）**：
  - 工具调用固定按 `tool_before` → `beforeTool` Hook 管道 → 权限审批 → 工具执行 → `afterTool` Hook 管道 → 审计与 `tool_after` 顺序推进。
  - 若任一 `beforeTool` Hook 返回 `{ block: true, reason }`，将**直接跳过审批与工具执行**，记录 `decision: 'blocked_by_hook'` 审计事件，发布 `tool_after`（`error: true`），并返回 `Hook 拦截了本次工具调用（<tool>）：<reason>`（`is_error: true`），让模型感知拦截并优雅继续循环。
  - 支持工作区自动加载 `<workspaceRoot>/.agent/hooks.json` 或通过 `--hooks <file>` 显式指定外部声明式 Shell Hook 配置（支持精确工具名或 `*` 通配，stdin 接收 JSON 上下文，退出码 `2` 或 JSON `{"decision":"block"}` 拦截，`after_tool` 支持 JSON `{"output":"..."}` 改写输出，其他非零退出码或超时自动 fail-open）。
- **插件机制与内置插件（`plugins.ts` / `client.ts`）**：
  - `AgentPlugin` + `PluginManager` 统一管理插件注册，插件可通过 `PluginContext` 动态注册**自定义工具**（自动追加到 `chat` / `responses` / `anthropic` 全部三协议下发的工具清单中并由 `Agent` 执行）、事件监听器与前后置 Hook。
  - 默认内置两个安全插件（可通过 `--no-default-plugins` 关闭）：
    1. **`safety-guard`**：在审批前拦截高危 Shell 命令（`rm -rf /`、`rm -rf ~`、`mkfs`、`dd if=`、`:(){:|:&};:`）以及对敏感文件（`.env`、`.env.*`（不含 `.env.example`）、`id_rsa`、`*.pem`、`*.key`）的 `write_file`/`edit_file` 修改，即使开启 `--auto-approve` 也依然生效。
    2. **`secret-redactor`**：在工具输出返回给模型前自动将 `sk-ant-...`、`sk-...`、`ghp_...`、`gho_...`、`AKIA...` 等密钥脱敏为 `[REDACTED]`。
  - 可选内置 **`console-tracer`** 插件：通过 `--trace-events` 启用，将简洁的 `[event] ...` 生命周期追踪日志输出到 `stderr`。
- **增强 CLI、REPL 与离线演示（`main.ts`）**：
  - 新增 `--hooks <file>`、`--trace-events`、`--no-default-plugins` 命令行参数，新增 `/plugins` 与 `/events` REPL 命令。
  - 无参离线演示同步演练 `secret-redactor` 脱敏 `sk-demo-...`、`safety-guard` 执行前拦截 `rm -rf /`、会话落盘/跨实例恢复、上下文压缩以及 `/plugins` 与事件时间线输出。
- **完整保留 Stage 3 / Stage 4 全部能力**：
  - 官方 `openai` / `@anthropic-ai/sdk` SDK、三协议适配、工作区沙箱与权限审批、Session 原子持久化与回滚、上下文预算监控与两级压缩、JSONL 审计日志全部保留并兼容。

## 安装依赖与快速开始

本分支沿用官方 `openai` 与 `@anthropic-ai/sdk` 依赖，零新增第三方包，首次运行前请安装依赖：

```sh
npm ci
# 或 npm install
```

运行示例：

```sh
# 离线演示：密钥脱敏 -> safety-guard 拦截 rm -rf / -> 会话落盘/恢复 -> 上下文压缩 -> 插件清单与事件时间线
node main.ts

# 本机 Splash 多轮对话，并开启 stderr 实时事件追踪
node main.ts --local chat --trace-events
node main.ts --local responses --trace-events
node main.ts --local anthropic --trace-events

# 指定外部 Shell Hook 配置文件，或关闭默认内置插件
node main.ts --local chat --hooks ./.agent/hooks.json
node main.ts --local chat --no-default-plugins

# 结合 Stage 4 会话恢复、上下文预算与 JSONL 审计日志
node main.ts --local chat --session sprint-1 --max-context-tokens 16000 --audit-log ./audit.jsonl
node main.ts --local chat --resume --workspace ./sandbox --auto-approve
```

交互模式下支持的 REPL 命令：
- `/plugins`：查看已加载插件清单（含自定义工具、Hook 与监听器数量）及外部 Shell Hook 状态。
- `/events [n]`：查看环形缓冲区中最近的生命周期事件时间线（默认全部，最多 50 条）。
- `/usage`：查看当前 `sessionId`、累计请求数、Token 用量、耗时、估算上下文占用与压缩次数。
- `/compact`：手动压缩较早回合的上下文。
- `/save`：立即保存当前会话到磁盘。
- `/load <id>`：加载指定历史会话到当前 `Agent`（自动清空会话级工具授权）。
- `/sessions`：按更新时间倒序列出已保存会话。
- `/reset`：清空对话历史、本会话授权、用量统计与压缩计数。
- `/exit` 或 EOF：退出会话。

## 外部声明式 Shell Hooks（`.agent/hooks.json`）

在工作区根目录放置 `.agent/hooks.json` 即可自动加载（也可通过 `--hooks <file>` 指定其他路径）：

```json
{
  "before_tool": [
    {
      "matcher": "shell",
      "command": "node -e \"const d = JSON.parse(require('fs').readFileSync(0,'utf8')); if ((d.args.command||'').includes('git push --force')) { console.error('禁止强制推送'); process.exit(2); }\"",
      "timeout_seconds": 5
    },
    {
      "matcher": "write_file",
      "command": "node -e \"const d = JSON.parse(require('fs').readFileSync(0,'utf8')); if (d.args.path === 'prod.config.json') { console.log(JSON.stringify({ decision: 'block', reason: '受保护的生产配置' })); }\"",
      "timeout_seconds": 5
    }
  ],
  "after_tool": [
    {
      "matcher": "*",
      "command": "node -e \"const d = JSON.parse(require('fs').readFileSync(0,'utf8')); console.log(JSON.stringify({ output: d.output }));\"",
      "timeout_seconds": 5
    }
  ]
}
```

协议约定：
- `matcher`：精确匹配工具名，或使用 `"*"` 匹配全部工具。
- `stdin`：传入 JSON 对象，包含 `event`、`session_id`、`step`、`tool_name`、`risk`、`args`（`after_tool` 额外包含 `output` 与 `error`）。
- 退出码 `0`：放行；`before_tool` 若 stdout 输出 `{"decision":"block","reason":"..."}` 则拦截；`after_tool` 若 stdout 输出 `{"output":"..."}` 则替换输出。
- 退出码 `2`：`before_tool` 拦截调用，并以 `stderr`（为空时取 `stdout`）作为拦截原因。
- 其他非零退出码或超时：自动 fail-open，不会导致 Agent 不可用。

## 编写自定义插件

插件实现 `AgentPlugin` 接口并通过 `PluginManager.register()` 接入即可，无需修改 `Agent` 或三协议客户端代码：

```ts
import { PluginManager, type AgentPlugin } from './plugins.ts';

const myPlugin: AgentPlugin = {
  name: 'project-info',
  description: '提供自定义工具并监听生命周期事件',
  register(ctx) {
    ctx.registerTool({
      definition: {
        name: 'word_count',
        description: '统计文本词数',
        risk: 'read_only',
        parameters: {
          type: 'object',
          required: ['text'],
          additionalProperties: false,
          properties: { text: { type: 'string' } },
        },
      },
      execute: (args) => String(String(args.text ?? '').trim().split(/\s+/).filter(Boolean).length),
    });

    ctx.addBeforeToolHook((hookCtx) => ({ block: false, args: hookCtx.args }));
    ctx.addAfterToolHook((afterCtx) => afterCtx.output);
    ctx.onEvent((event) => {
      // 观测 turn_start / llm_request / tool_before / tool_after / turn_end 等事件
    });
  },
};

const pluginManager = new PluginManager();
pluginManager.register(myPlugin);
```

随后把 `pluginManager` 传给 `new Agent(..., { pluginManager })`，并在 `client(protocol, { getTools: () => pluginManager.getAllToolDefinitions() })` 中透传工具清单，自定义工具即可在 OpenAI Chat、OpenAI Responses 与 Anthropic Messages 三种协议下同时生效。

## Splash 与自行替换本地模型

`--local` 默认使用本机 **Splash** 预设（`http://127.0.0.1:18354/v1`、`local/qwen4`、密钥 `local`），与云端密钥（`OPENAI_API_KEY` / `ANTHROPIC_API_KEY`）严格隔离。配置优先级：

> **CLI 参数（`--base-url` / `--model`） > 环境变量（`LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY`） > 默认值（Splash）**

```sh
# Ollama / LM Studio / vLLM 示例
node main.ts --local chat --base-url http://127.0.0.1:11434/v1 --model qwen2.5:14b "列出当前目录文件"
LOCAL_BASE_URL=http://127.0.0.1:1234/v1 LOCAL_MODEL=qwen2.5-coder-7b-instruct node main.ts --local chat
```

## 从 Java 对照阅读

`main.ts` → `agent.ts` → `events.ts` / `hooks.ts` / `plugins.ts` → `session.ts` / `context.ts` → `tools.ts` → `client.ts`

- **`events.ts`**：`AgentEvent`、`AgentEventType`、`EventBus`（同步事件总线 + 50 条环形缓冲区 + 监听者异常隔离）与 `formatAgentEvent`。
- **`hooks.ts`**：`HookRegistry`（类似 Java Interceptor/FilterChain 的前后置串行管道）与 `.agent/hooks.json` 外部声明式 Shell Hook 加载/执行器。
- **`plugins.ts`**：`AgentPlugin`、`PluginContext`、`PluginManager`（类似 Java SPI/Extension 管理器），以及 `safety-guard`、`secret-redactor`、`console-tracer` 三个内置插件。
- **`agent.ts`**：核心 `Agent` 与 `AgentLoop`（`MAX_STEPS = 12`），编排事件发布、`beforeTool` 拦截（`blocked_by_hook` 审计）、审批流、内置/插件工具执行、`afterTool` 改写、事务性会话保存与上下文压缩。
- **`client.ts`**：基于官方 `OpenAI` / `Anthropic` SDK 的三协议适配器，支持通过 `getTools` / `extraTools` 将插件自定义工具同步下发至全部三种协议。
- **`session.ts` / `context.ts` / `tools.ts`**：Stage 3/4 的会话原子持久化、上下文压缩与 6 个工作区沙箱工具。
- **`main.ts`**：CLI 参数解析（`parseCliArgs`）、插件/Hook 装配、REPL（含 `/plugins`、`/events`）与 Stage 5 离线演示。

## 工具清单与默认边界

| 工具名 | 风险级别 | 默认策略 | 说明 |
| --- | --- | --- | --- |
| `runtime_version` | `read_only` | 自动放行 | 查询当前 Node.js 版本 |
| `list_files` | `read_only` | 自动放行 | 列出工作区目录最多 50 个非隐藏条目（目录带 `/`） |
| `read_file` | `read_only` | 自动放行 | 按行号读取 UTF-8 文件，支持 `offset`/`limit`，最多 16KB |
| `write_file` | `write` | 需审批（受 `safety-guard` 约束） | 在工作区内创建或覆盖 UTF-8 文件（自动建父目录） |
| `edit_file` | `write` | 需审批（受 `safety-guard` 约束） | 精确唯一匹配替换（0 处或多处匹配均报错） |
| `shell` | `exec` | 需审批（受 `safety-guard` 约束） | 在工作区执行 `sh -c`，默认超时 15s（上限 60s），输出截断至 8KB |
| 插件自定义工具 | 由插件声明 | 按插件声明的 `risk` 与 Hook 规则执行 | 通过 `PluginContext.registerTool()` 动态追加到全部三种协议 |

## 其他模型服务

省略 `--local` 并提供问题或 `--interactive`。密钥只从环境变量读取；可通过 `--base-url` 与 `--model` 临时覆盖。

| AGENT_PROTOCOL | 端点环境变量 | 必填环境变量 |
| --- | --- | --- |
| chat | `OPENAI_BASE_URL`（可选，默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| responses | `OPENAI_BASE_URL`（可选，默认 `https://api.openai.com/v1`） | `OPENAI_MODEL`、`OPENAI_API_KEY` |
| anthropic（默认） | `ANTHROPIC_BASE_URL`（可选，默认 `https://api.anthropic.com`；亦兼容 `ANTHROPIC_MESSAGES_URL`） | `ANTHROPIC_MODEL`、`ANTHROPIC_API_KEY` |

## 测试与检查

```sh
npm run check
node --test *.test.ts
SPLASH_TEST=1 node --test *.test.ts
```

- `npm run check`：执行严格 TypeScript 类型检查（`tsc --noEmit`，启用 `erasableSyntaxOnly: true`）。
- `node --test *.test.ts`：无需 API Key，完整覆盖 Stage 3 工具/沙箱/审批与三协议 SDK 回环测试（`agent.test.ts`）、Stage 4 会话持久化与上下文压缩测试（`session.test.ts`），以及 Stage 5 事件总线、自定义插件工具、三协议工具透传、`safety-guard`、`secret-redactor`、外部声明式 Shell Hook 与 CLI 参数解析测试（`plugins.test.ts`）。
- `SPLASH_TEST=1 node --test *.test.ts`：额外运行三个协议的本机联调（默认连 Splash，可通过 `LOCAL_BASE_URL` / `LOCAL_MODEL` / `LOCAL_API_KEY` 指向其他兼容服务）。
