# Python 3.10+ Coding Agent

> **当前分支：`stage-3-tools-approval`（第三阶段：文件/Shell 工具、工作目录沙箱与权限审批）**
>
> 零第三方依赖，沿用第二阶段手写 HTTP/SSE 多协议传输，扩展为 6 个受控工具与人类在环（Human-in-the-Loop）审批机制。后续进阶可关注 `prod-sdk`（官方 SDK 生产化实现）。

## 与上一阶段（`stage-2-multi-protocol`）的区别与强化点

| 维度 | Stage 2（`stage-2-multi-protocol`） | Stage 3（`stage-3-tools-approval`） |
| --- | --- | --- |
| 工具能力 | 仅 1 个只读 `command` 工具（`list_files` / `runtime_version`） | 6 个统一工具：`runtime_version`、`list_files`、`read_file`、`write_file`、`edit_file`、`shell` |
| 风险分级 | 全部为固定只读 | 明确分为 `read_only`、`write`、`exec` 三级 |
| 工作目录沙箱 | 仅固定扫描当前目录 `.` | 新增 `--workspace <dir>` 与 `resolve_workspace_path`，限制所有读写/命令在规范化工作区内，防御 `..` 穿越、越界绝对路径和符号链接逃逸 |
| 权限审批 | 无审批流程 | 非只读工具默认 **fail-closed**，支持 `[y] 允许本次` / `[a] 本会话自动允许` / `[n] 拒绝`；拒绝时不产生副作用并把拒绝消息回传模型；`/reset` 同步清空会话授权 |
| 循环上限 | 单轮最多 8 次模型调用 | 提升至 `MAX_STEPS = 12`（适配“读 → 改 → 验证”多步工具链） |
| CLI 参数 | `--local`、`--interactive`、`--no-stream` | 新增 `--workspace <dir>`、`--auto-approve` |
| 代码结构 | `main.py`、`agent.py`、`client.py` | 新增 `tools.py` 承载工具 Schema、沙箱校验与审批请求模型；全模块保持显式 `__init__`，零 `@dataclass` 魔法 |

独立命令行示例。直接使用 Python 标准库实现，无需 AI SDK。以下命令都在本模块目录运行。

## 快速开始

```sh
# 离线演示（在临时目录安全运行，演示只读自动放行、write_file 批准执行、edit_file 拒绝后优雅收尾）
python3 main.py

# 本机 Splash 多轮对话，任选一种协议并指定工作目录
python3 main.py --local chat --workspace /tmp/demo-ws
python3 main.py --local responses --workspace /tmp/demo-ws
python3 main.py --local anthropic --workspace /tmp/demo-ws

# 单次提问，关闭流式输出
python3 main.py --local chat --no-stream "请调用 runtime_version 查询运行时版本"

# 受控测试目录下跳过交互审批（生产环境慎用）
python3 main.py --local chat --workspace /tmp/demo-ws --auto-approve
```

`--local` 使用 `http://127.0.0.1:18354/v1` 的 `local/qwen4`，不发送云端密钥。用 `splash status` 确认本机服务可用。`--interactive` 可在单次提问后继续输入。`/reset` 清空会话历史与“本会话自动允许”的工具授权，`/exit` 或 EOF 退出。

建议依次输入体验：

```text
列出当前工作目录文件。
在 notes/hello.txt 写入两行自我介绍。
把 notes/hello.txt 中的某句话改一下（审批提示时按 n 拒绝，观察模型如何处理）。
运行一条只读命令查看当前目录内容。
/reset
/exit
```

## 工具与安全边界

| 工具 | 风险级别 | 默认策略 | 说明 |
| --- | --- | --- | --- |
| `runtime_version` | `read_only` | 自动放行 | 返回 `platform.python_version()` |
| `list_files` | `read_only` | 自动放行 | 列出工作目录内最多 50 个非隐藏条目（目录加 `/`） |
| `read_file` | `read_only` | 自动放行 | 按 `offset`/`limit` 读取 UTF-8 文本，带行号，超出 16KB 截断 |
| `write_file` | `write` | 需审批 | 工作目录内写入 UTF-8 文件，必要时自动创建父目录 |
| `edit_file` | `write` | 需审批 | 精确替换 `old_text` → `new_text`，要求唯一匹配（0 处或多处均报错） |
| `shell` | `exec` | 需审批 | 在 `workspace_root` 下执行命令，默认超时 15s（上限 60s），输出截断至 8KB |

## 从 Java 对照阅读

`main.py` → `agent.py` → `tools.py` → `client.py`

- 先在 `Agent.send` 与 `Agent._run_call` 设断点：每次推理后先按 `ToolSpec.risk` 判断是否需要调用 `Approver`（类似 Java 的 `Function<ApprovalRequest, ApprovalDecision>`），未配置 `Approver` 时默认拒绝（fail-closed）。
- `Call`、`Reply`、`Client`、`ToolSpec`、`ApprovalRequest` 均显式编写 `__init__` / `__repr__` / `__eq__`，直接对应 Java 的构造方法、`toString()` 与 `equals()`。
- `resolve_workspace_path` 对应 Java NIO 的 `toRealPath()` + `startsWith(workspaceRoot)` 校验，且对尚不存在的新文件会沿祖先目录检查真实路径，防止通过符号链接目录写入工作区外。
- `client.py` 沿用第二阶段的手写 HTTP 与 SSE 解析，自动向三种协议下发全部 6 个工具的 Schema。

## 其他模型服务

省略 `--local` 并提供问题或 `--interactive`。密钥只从环境变量读取。只连接可信服务，提示词、消息历史和工具返回内容会发送至对应端点。

| AGENT_PROTOCOL | 端点 | 必填环境变量 |
| --- | --- | --- |
| chat | OPENAI_BASE_URL 后加 /chat/completions | OPENAI_MODEL、OPENAI_API_KEY |
| responses | OPENAI_BASE_URL 后加 /responses | OPENAI_MODEL、OPENAI_API_KEY |
| anthropic（默认） | ANTHROPIC_MESSAGES_URL 完整地址 | ANTHROPIC_MODEL、ANTHROPIC_API_KEY |

默认基地址为 `https://api.openai.com/v1`，Anthropic 默认 `https://api.anthropic.com/v1/messages`。示例仍不涉及会话持久化、上下文压缩、Hook/插件或 MCP/SubAgent。

## 测试

```sh
python3 -m unittest -v
SPLASH_TEST=1 python3 -m unittest -v
```

第一条完全离线，覆盖 6 个工具、路径穿越与符号链接逃逸拦截、`edit_file` 匹配校验、`shell` 超时与输出截断，以及 `allow_once` / `allow_session` / `deny` / fail-closed 与 `reset()` 行为。第二条额外联调本机 Splash 三种协议。
