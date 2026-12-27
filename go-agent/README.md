# Go 1.22+ Coding Agent

> **当前分支：`stage-3-tools-approval`（第三阶段：文件/Shell 工具、工作目录沙箱与权限审批）**
>
> **与上一阶段（`stage-2-multi-protocol`）的区别与强化点**：
> - **6 个统一工具（`tools.go`）**：由原来的单个 `command` 工具升级为 6 个结构化工具，按风险分为只读（`runtime_version`、`list_files`、`read_file`）、写入（`write_file`、`edit_file`）和命令执行（`shell`），同步发送至 Chat Completions / Responses / Anthropic Messages 三种协议。
> - **工作目录沙箱（Workspace Sandbox）**：所有文件与命令操作统一约束在规范化后的 `WorkspaceRoot`（默认 `.`，可通过 `--workspace <dir>` 指定）内；`resolvePath` 严格拦截 `..` 越界、沙箱外绝对路径和符号链接逃逸（包括 `write_file` 创建新文件时的祖先真实路径与悬空符号链接校验）。
> - **权限审批机制（Fail-Closed）**：引入 `ApprovalRequest`、`ApprovalDecision`（`AllowOnce` / `AllowSession` / `Deny`）与 `Agent.Approver` 回调；只读工具自动放行，写文件和命令执行必须审批，未配置 `Approver` 时默认拒绝；拒绝时不执行工具，而是返回错误工具结果让 Agent Loop 优雅继续；`Reset()` 会同时清空历史与本会话审批授权。
> - **Agent Loop 上限与 CLI 增强**：`maxSteps` 从 8 提升到 12 以适配多步“查看→编辑→验证”循环；新增 `--workspace <dir>` 与 `--auto-approve` 参数；交互审批与 REPL 共用同一个 `bufio.Scanner`，避免标准输入双重缓冲；无参离线演示在自动清理的临时目录中完整演示只读放行、写入审批通过与编辑被拒绝。
> - **代码结构**：新增 `tools.go`（沙箱路径校验与 6 个工具实现）与 `tools_test.go`（工具与沙箱安全单测），依然保持零外部依赖（纯 Go 标准库）。
> - 后续进阶请查看分支 `prod-sdk`（官方 SDK 生产化实现）。

独立命令行示例。直接使用 Go 标准库的 HTTP、JSON、流式读取和进程执行能力，无需任何第三方依赖或 AI SDK。以下命令都在本模块目录运行。

## 快速开始

```sh
# 离线演示：在临时目录中演示 list_files / read_file 自动放行、write_file 审批通过、edit_file 拒绝处理
go run .

# 本机 Splash 多轮对话，任选一种协议
go run . --local chat
go run . --local responses
go run . --local anthropic

# 指定工作目录沙箱，并开启单次提问
go run . --local chat --workspace /tmp/demo-project --interactive

# 仅在可信沙箱中跳过交互审批（自动放行写操作与 shell）
go run . --local chat --workspace /tmp/demo-project --auto-approve "列出文件并检查 Go 版本"

# 单次提问，关闭流式输出
go run . --local chat --no-stream "请调用 runtime_version 工具查询 Go 版本"
```

`--local` 使用 `http://127.0.0.1:18354/v1` 的 `local/qwen4`，不发送云端密钥。用 `splash status` 确认本机服务可用。`--workspace <dir>` 将所有文件读写与 `shell` 工作目录限制在目标目录内；`--auto-approve` 自动允许所有写/执行操作（默认关闭，交互模式下会逐次提示 `[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n)`）。`--interactive` 可在单次提问后继续输入。`/reset` 清空会话与已记住的会话授权，`/exit` 或 EOF 退出。

建议依次输入：

```text
记住项目代号 MANGO-725。
请调用 runtime_version 工具查询当前 Go 版本。只回答工具返回的完整版本。
请在当前目录写入一个 hello.txt，内容为 Hello Stage 3。
刚才的项目代号是什么？
/reset
/exit
```

## 从 Java 对照阅读

`main.go` → `agent.go` → `tools.go` → `client.go` → `stream.go`

先在 `Agent.Send` 和 `Agent.executeWithApproval` 停下。`Complete`、`Emit`、`Approver` 都是函数类型，分别类似 Java 的 `BiFunction`、`Consumer<String>` 和 `Function<ApprovalRequest, ApprovalDecision>`。`reply, err` 是 Go 显式返回结果与错误的惯用法，`nil` 表示没有错误；`defer` 在函数返回时自动清理资源（如关闭 HTTP 响应体或删除离线演示临时目录），类似 Java 的 `try-with-resources` / `try-finally`。

外层命令行循环每次接收一个用户问题，并与交互审批共用同一个 `bufio.Scanner` 读取标准输入。内层 Agent Loop 每次请求一次模型，若有工具调用，先按风险等级做审批检查，再按调用 ID 回填全部结果继续请求模型，每个问题最多 12 次模型调用。工具参数在完整响应结束后才解析执行；普通文本流式到达即显示；本轮失败不会提交半轮历史。

6 个工具与风险边界：

| 工具名 | 风险等级 | 默认行为 | 说明 |
| --- | --- | --- | --- |
| `runtime_version` | `RiskReadOnly` | 自动放行 | 返回 `runtime.Version()` |
| `list_files` | `RiskReadOnly` | 自动放行 | 列出工作目录内最多 50 个非隐藏条目（目录带 `/`） |
| `read_file` | `RiskReadOnly` | 自动放行 | 按行号读取 UTF-8 文件，支持 `offset`/`limit`，16KB 截断 |
| `write_file` | `RiskWrite` | 需要审批 | 写入 UTF-8 文件（自动建父目录），返回字节/行数 |
| `edit_file` | `RiskWrite` | 需要审批 | 精确替换唯一匹配文本（0 处或多处匹配均报错） |
| `shell` | `RiskExec` | 需要审批 | 在工作目录内执行 `sh -c`，默认 15s（上限 60s）超时，输出截断 8KB |

## 其他模型服务

省略 `--local` 并提供问题或 `--interactive`。密钥只从环境变量读取。只连接可信服务，提示词、消息历史和工具返回内容会发送至对应端点。

| AGENT_PROTOCOL | 端点 | 必填环境变量 |
| --- | --- | --- |
| chat | OPENAI_BASE_URL 后加 /chat/completions | OPENAI_MODEL、OPENAI_API_KEY |
| responses | OPENAI_BASE_URL 后加 /responses | OPENAI_MODEL、OPENAI_API_KEY |
| anthropic（默认） | ANTHROPIC_MESSAGES_URL 完整地址 | ANTHROPIC_MODEL、ANTHROPIC_API_KEY |

默认基地址为 `https://api.openai.com/v1`，Anthropic 默认 `https://api.anthropic.com/v1/messages`。示例仅覆盖文本与本地工具调用，未实现持久化、上下文压缩或多用户隔离。

## 测试

```sh
go test -v -count=1 ./...
SPLASH_TEST=1 go test -v -count=1 ./...
```

第一条无需模型或外部密钥，覆盖 6 个工具、路径穿越与符号链接逃逸拦截、`edit_file` 匹配校验、`shell` 超时与截断、审批（`AllowOnce` / `AllowSession` + `Reset` / `Deny` / fail-closed）以及多协议工具定义。第二条额外运行三个协议对接本机 Splash 的三轮对话集成测试。
