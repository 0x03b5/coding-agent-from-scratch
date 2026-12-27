# TypeScript · Node.js 24+ Coding Agent

> **当前分支：`stage-3-tools-approval`（第三阶段：文件/Shell 工具、工作区沙箱与权限审批）**
>
> **与上一阶段（`stage-2-multi-protocol`）的区别与强化点**：
> - 新增独立工具模块 `tools.ts`，将原先单一只读工具扩展为 **6 个统一工具**：只读自动放行（`runtime_version`、`list_files`、`read_file`）、写入需审批（`write_file`、`edit_file`）、命令执行需审批（`shell`）。
> - 引入 **工作区沙箱（Workspace Sandbox）**：`resolveWorkspacePath` 基于规范化后的 `workspaceRoot` 校验所有路径，拦截 `..` 越界、外部绝对路径，以及符号链接（含新建文件父目录链接与失效符号链接）逃逸。
> - 引入 **权限审批机制（Approval Workflow）**：`Agent` 支持 `Approver` 与 `allow_once` / `allow_session` / `deny` 三种决策，未配置时默认 fail-closed 拒绝高风险操作；拒绝时不执行工具而是回填错误工具结果，会话授权随 `/reset` 一并清空。
> - 单轮模型调用上限 `MAX_STEPS` 由 `8` 提升至 `12`；CLI 新增 `--workspace <dir>` 与 `--auto-approve`，REPL 与审批提示共用 `node:readline/promises`；离线演示改为在临时目录中安全演练只读放行、审批写入与拒绝编辑。
> - 后续进阶请查看分支 `prod-sdk`（官方 SDK 生产化实现）。

独立命令行示例。零运行时依赖，直接使用 Node.js 24 原生 TypeScript 执行、内置 `fetch`、JSON 和 SSE 流式读取能力，无需 AI SDK。以下命令都在本模块目录运行。

## 与上一阶段（`stage-2-multi-protocol`）的区别与强化点

- **6 个统一编码工具（`tools.ts`）**：
  - `runtime_version`（`read_only`）：查询当前 Node.js 版本。
  - `list_files`（`read_only`）：列出工作区内指定目录最多 50 个非隐藏条目，目录末尾带 `/`。
  - `read_file`（`read_only`）：按 1-based 行号读取 UTF-8 文本文件，支持 `offset`/`limit`，在 16KB 或行数上限处清晰截断。
  - `write_file`（`write`，需审批）：在工作区内创建或覆盖 UTF-8 文本文件（自动创建父目录），返回字节数与行数摘要。
  - `edit_file`（`write`，需审批）：要求 `old_text` 在文件中精确唯一匹配（0 处或多处均报错）后再替换。
  - `shell`（`exec`，需审批）：在工作区目录执行 `sh -c`，默认超时 15 秒（最大 60 秒，超时终止整个进程组），合并捕获 stdout/stderr 并截断至 8KB。
- **工作区沙箱与权限审批**：
  - 所有文件工具均经 `resolveWorkspacePath` 限制在 `workspaceRoot` 内；`shell` 的工作目录固定为规范化后的 `workspaceRoot`。
  - 交互式 CLI 审批打印 `[WRITE]` / `[EXEC]` 风险标签与摘要，支持 `[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n)`。
- **循环上限、CLI 参数与代码结构**：
  - `MAX_STEPS` 从 `8` 提升到 `12`，适应“查目录 → 读文件 → 写/改文件 → 运行验证”的多步链路。
  - 新增 `--workspace <dir>` 与 `--auto-approve`，三协议（`chat` / `responses` / `anthropic`）均下发全部 6 个工具定义。
  - 代码结构拆分为 `main.ts → agent.ts → tools.ts → client.ts`，职责清晰且保持最小化。

## 快速开始

```sh
# 离线演示：在临时工作区演练只读自动放行、审批通过写入和审批拒绝编辑，结束后自动清理。
node main.ts

# 本机 Splash 多轮对话，任选一种协议
node main.ts --local chat
node main.ts --local responses
node main.ts --local anthropic

# 指定沙箱工作区目录，或启用自动审批
node main.ts --local chat --workspace ./sandbox
node main.ts --local chat --workspace ./sandbox --auto-approve --no-stream "列出目录并读取 README.md"
```

`--local` 使用 `http://127.0.0.1:18354/v1` 的 `local/qwen4`，不发送云端密钥。用 `splash status` 确认本机服务可用。`--interactive` 可在单次提问后继续输入。`/reset` 清空会话与本会话已授权的工具集合，`/exit` 或 EOF 退出。只有本进程保留历史。

当模型调用 `write_file`、`edit_file` 或 `shell` 时，CLI 会显示风险标签与摘要：

```text
[审批请求] [WRITE] write_file
摘要: 写入文件 hello.txt（14 字节）
[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n):
```

## 从 Java 对照阅读

`main.ts` → `agent.ts` → `tools.ts` → `client.ts`

- **`main.ts`**：命令行入口、参数解析、基于 `node:readline/promises` 的交互式 REPL 与审批器，以及临时目录离线演示。
- **`agent.ts`**：核心 `Agent` 与 `AgentLoop`（`MAX_STEPS = 12`）、`sessionApproved` 会话授权集合与审批拦截逻辑。`Emit` 类似 Java 的 `Consumer<String>`，`Approver` 类似 `Function<ApprovalRequest, ApprovalDecision>`。
- **`tools.ts`**：6 个工具的 JSON Schema 与风险分级、`resolveWorkspacePath` 沙箱路径校验，以及文件与子进程执行实现。
- **`client.ts`**：三种协议的请求体构造（下发全部 6 个工具）、非流式响应解析与 SSE 流式解析。

Node 24 能直接运行这里的 TypeScript；仅静态检查需要先 `npm ci`，再 `npm run check`。

## 工具清单与默认边界

| 工具名 | 风险级别 | 默认策略 | 说明 |
| --- | --- | --- | --- |
| `runtime_version` | `read_only` | 自动放行 | 查询当前 Node.js 版本 |
| `list_files` | `read_only` | 自动放行 | 列出工作区目录最多 50 个非隐藏条目（目录带 `/`） |
| `read_file` | `read_only` | 自动放行 | 按行号读取 UTF-8 文件，支持 `offset`/`limit`，最多 16KB |
| `write_file` | `write` | 需审批 | 在工作区内创建或覆盖 UTF-8 文件（自动建父目录） |
| `edit_file` | `write` | 需审批 | 精确唯一匹配替换（0 处或多处匹配均报错） |
| `shell` | `exec` | 需审批 | 在工作区执行 `sh -c`，默认超时 15s（上限 60s），输出截断至 8KB |

## 其他模型服务

省略 `--local` 并提供问题或 `--interactive`。密钥只从环境变量读取。只连接可信服务，提示词、消息历史和工具返回的文件内容会发送至对应端点。

| AGENT_PROTOCOL | 端点 | 必填环境变量 |
| --- | --- | --- |
| chat | OPENAI_BASE_URL 后加 /chat/completions | OPENAI_MODEL、OPENAI_API_KEY |
| responses | OPENAI_BASE_URL 后加 /responses | OPENAI_MODEL、OPENAI_API_KEY |
| anthropic（默认） | ANTHROPIC_MESSAGES_URL 完整地址 | ANTHROPIC_MODEL、ANTHROPIC_API_KEY |

默认基地址为 `https://api.openai.com/v1`，Anthropic 默认 `https://api.anthropic.com/v1/messages`。示例尚未实现会话持久化、上下文压缩、插件/Hook 或 MCP/SubAgent。

## 测试

```sh
node --test *.test.ts
SPLASH_TEST=1 node --test *.test.ts
```

第一条不需要模型，覆盖历史提交与回滚、流式工具参数拼接、6 个工具行为、路径越界与符号链接逃逸拦截、`edit_file` 0/多处匹配校验、`shell` 超时与截断，以及权限审批（`allow_once` / `allow_session` / `reset` / `deny`）。第二条额外运行三个协议的本机 Splash 联调。
