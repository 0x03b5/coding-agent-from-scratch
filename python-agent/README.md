# Python 3.10+ Coding Agent

> **当前分支：`stage-6-mcp-subagent`（第六阶段：MCP stdio 客户端、SubAgent 委派与有界并发任务调度）**
>
> 在 Stage 5（事件总线、插件机制、前置/后置 Hook 与内置安全/脱敏插件）的基础上，继续保持零新增第三方依赖（仅使用 `openai` / `anthropic` 官方 SDK 与 Python 标准库），新增标准 `stdio` JSON-RPC 2.0 MCP 客户端与工具桥接（`mcp.py`），以及隔离上下文的 SubAgent 委派器与有界并发任务调度器（`subagent.py`）。

## 分支渐进学习路线

1. **`stage-1-basic-loop`**：Stage 1 · Mini Agent 起步（单轮单协议工具调用）。
2. **`stage-2-multi-protocol`**：零依赖手写 `urllib` + SSE 生成器，看清 OpenAI Chat / Responses / Anthropic Messages 三种协议的底层报文。
3. **`stage-3-tools-approval`**：在零依赖基础上引入 6 个文件/Shell 工具、工作目录沙箱与人工权限审批。
4. **`stage-4-session-context`**：切换官方 `openai` / `anthropic` SDK，补齐超时重试、用量与 JSONL 审计、本地会话持久化、跨实例恢复与按轮次边界的上下文压缩。
5. **`stage-5-events-hooks`**：新增 `EventBus`、`HookRegistry` + 外部 `.agent/hooks.json` Shell Hook、`PluginManager` 与内置默认插件（`safety-guard`、`secret-redactor`）及可选事件追踪插件（`console-tracer`）。
6. **`stage-6-mcp-subagent`（当前分支）**：新增 `mcp.py`（`stdio` JSON-RPC 2.0 `McpStdioClient` + `McpManager` + `.agent/mcp.json`）与 `subagent.py`（`SubAgentRunner` + `TaskScheduler` + `SubAgentPlugin`），支持远端 MCP 工具无缝接入安全/脱敏/审批/三协议链路，以及隔离只读优先、防递归、可并发的 SubAgent 编排。

## 与上一阶段（`stage-5-events-hooks`）的区别与强化点

| 维度 | 上一阶段（`stage-5-events-hooks`） | `stage-6-mcp-subagent`（当前分支） |
| --- | --- | --- |
| 外部工具生态（MCP） | 自定义工具需在 Python 代码内编写插件 | 新增 `mcp.py`：标准 **stdio JSON-RPC 2.0** 客户端（`initialize` / `notifications/initialized` / `tools/list` / `tools/call`），支持后台读线程 + `Condition` 超时控制与 EOF 检测，自动加载 `.agent/mcp.json` 或 `--mcp-config <file>` |
| MCP 命名空间与安全链路 | 无 | `McpManager` 将远端工具以 `mcp__<server>__<tool>` 注册进 `PluginManager`：按 `readOnlyHint` 映射为 `read_only` 或 `exec`，天然复用 `before_tool` / `approver` / `secret-redactor` / `EventBus` / `audit_logger` 及全部三种 SDK 协议 |
| SubAgent 隔离委派 | 单 Agent 串行执行，所有中间读取堆积在主历史中 | 新增 `subagent.py`（`SubAgentRunner` + `SubAgentPlugin`）：为每次子任务创建独立历史、角色专属提示词（`research` / `reviewer` / `implementer`）和有界 `max_steps`（默认 6、上限 8）的子 `Agent`，默认严格只读且强制防递归（子代理永不拥有 `delegate_task` / `run_parallel_tasks`） |
| 有界并发调度与线程安全 | 单线程事件总线与用量统计 | 新增 `TaskScheduler`（`ThreadPoolExecutor`，默认并发 3、最高 5，CLI `--max-concurrency`）：严格保序返回结果并隔离兄弟失败；`EventBus`、`HookRegistry`、`SessionUsage`、`JsonlAuditLogger` 全面加固 `threading.Lock`，支持子代理 Token 用量实时线程安全汇总到父会话 |
| 生命周期事件 | 7 类事件 | 新增 `subagent_start` 与 `subagent_end` 两类事件，完整串联主/子代理可观测时间线 |
| CLI / REPL 与离线演示 | 支持 `/plugins`、`/events` | 新增 `--mcp-config`、`--max-concurrency` 参数与 `/mcp`、`/tasks` 命令，并在退出 `finally` 中安全关闭所有 MCP 子进程；无参离线演示升级为端到端真实 stdio MCP + 2 路并发只读 SubAgent + 脱敏/安全 Hook + 会话压缩 |

## 安装依赖与快速开始

以下命令都在 `python-agent/` 目录运行：

```sh
# 1. 创建虚拟环境并安装官方 SDK（零新增第三方依赖）
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt

# 2. Stage 6 离线演示（零 API Key：真实 stdio MCP + 脱敏/安全拦截 + 2 路并发 SubAgent + 持久化/压缩 + 事件时间线）
.venv/bin/python main.py

# 3. 本机 Splash 多轮对话（自动加载 <workspace>/.agent/mcp.json，启用并发 SubAgent 与事件追踪）
.venv/bin/python main.py --local chat --workspace /tmp/demo-ws --trace-events
.venv/bin/python main.py --local responses --workspace /tmp/demo-ws --mcp-config /tmp/demo-ws/.agent/mcp.json --max-concurrency 4
.venv/bin/python main.py --local anthropic --workspace /tmp/demo-ws --audit-log /tmp/demo-audit.jsonl
```

### Stage 6 新增 CLI 参数

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `--mcp-config <file>` | 自动检测 `<workspace>/.agent/mcp.json` | 指定 MCP 服务器 JSON 配置文件 |
| `--max-concurrency <n>` | `3`（上限 `5`） | 限制 `run_parallel_tasks` 并发执行子代理的线程池大小 |

（完整保留 Stage 3 / 4 / 5 的 `--hooks`、`--trace-events`、`--no-default-plugins`、`--session`、`--session-dir`、`--resume`、`--max-context-tokens`、`--audit-log`、`--timeout`、`--max-retries`、`--base-url`、`--model`、`--auto-approve` 等全部参数。）

### 交互模式（REPL）命令

- `/mcp`：查看当前已连接的 MCP 服务器状态、命令、超时设置及发现的 `mcp__<server>__<tool>` 工具与风险分级。
- `/tasks [n]`：查看最近 `n` 条（默认 20 条）SubAgent 单任务与并发任务的执行状态、角色、模式（`ro`/`rw`）、Token 消耗与耗时。
- `/plugins`：查看已加载插件清单（包含 `safety-guard`、`secret-redactor`、`subagent-orchestrator` 及各 `mcp:<server>` 桥接插件）与 Hook 管道状态。
- `/events [n]`：查看 `EventBus` 环形缓冲中的生命周期事件时间线（含 `subagent_start` 与 `subagent_end`）。
- `/usage`、`/sessions`、`/save`、`/load <id>`、`/compact`、`/reset`、`/exit`：与前序阶段一致，其中 `/usage` 会包含子代理汇总回来的 Token 与请求次数。

## MCP 配置示例（`.agent/mcp.json`）

在工作目录放置 `.agent/mcp.json`（或通过 `--mcp-config <file>` 指定）：

```json
{
  "mcpServers": {
    "demo": {
      "command": "python3",
      "args": ["tools/my_mcp_server.py"],
      "env": {
        "LOG_LEVEL": "info"
      },
      "timeout_seconds": 15
    }
  }
}
```

工作机制：
1. 启动时通过 `subprocess.Popen` 在 `workspace_root` 下拉起子进程，使用换行分隔的 **JSON-RPC 2.0 over stdio** 完成 `initialize`（`protocolVersion: "2024-11-05"`）→ `notifications/initialized` → `tools/list`。
2. 独立后台线程持续读取 `stdout` 并用 `threading.Condition` 按整数 `id` 唤醒等待线程（自动忽略服务端通知，支持可靠单次请求超时与子进程异常退出 EOF 快速报错），另起线程排空 `stderr` 避免管道死锁。
3. 发现的工具注册为 `mcp__<server_name>__<tool_name>`：`annotations.readOnlyHint == true` 映射为 `read_only` 自动放行，否则映射为 `exec` 默认需要人工审批（无 `approver` 时 fail-closed）。
4. 退出 REPL 或发生异常时，主入口 `finally` 块调用 `mcp_manager.close_all()` 优雅终止并回收所有 MCP 子进程。

## SubAgent 委派与并发架构

`SubAgentPlugin`（`subagent-orchestrator`）向主 Agent 注册两个编排工具：

- **`delegate_task`**：委派单个隔离的子任务（参数：`prompt`、`role`、`allow_write`、`max_steps`）。
- **`run_parallel_tasks`**：通过 `TaskScheduler` 的 `ThreadPoolExecutor` 以有界并发度并行执行多个子任务（参数：`tasks`、`max_concurrency`），**按输入顺序返回结果**且**单个失败绝不拖垮兄弟任务**。

核心隔离与安全边界：
1. **上下文隔离**：每个子代理拥有全新的空 `history` 与独立子 `session_id`，不读取也不污染父会话历史，且不落盘到 `/sessions`。
2. **角色与步数约束**：支持 `research`、`reviewer`、`implementer` 三种角色提示词；`max_steps` 默认 6，硬上限 8。
3. **只读优先与审批继承**：默认 `allow_write=False` 仅白名单开放 `runtime_version` / `list_files` / `read_file`；开启 `allow_write=True` 才开放完整 6 个工作区工具并沿用父 `approver`（未配置时 fail-closed）与共享 `HookRegistry`（`safety-guard` + `secret-redactor`）。
4. **防递归深度护栏**：子代理的 `PluginManager` 永不注册也不放行 `delegate_task` 与 `run_parallel_tasks`，杜绝失控递归展开。
5. **可观测与预算汇总**：共享线程安全的 `EventBus`（发布 `subagent_start` / `subagent_end`）与 `SessionUsage`（子代理用量实时线程安全 `merge()` 回父会话）。

## 从 Java 对照阅读

`main.py` → `agent.py` → `mcp.py` → `subagent.py` → `events.py` → `hooks.py` → `plugins.py` → `session.py` → `tools.py` → `client.py`

- **`mcp.py`**：对应 Java 的 `ProcessBuilder` + 后台读线程 + `CompletableFuture` 请求关联表；在 Python 中使用 `subprocess.Popen` + `threading.Thread` + `threading.Condition` 显式实现，所有 DTO（`McpServerConfig`、`McpToolInfo`）手写 `__init__`/`__repr__`/`__eq__`（无 `@dataclass` 魔法）。
- **`subagent.py`**：对应 Java 的 `ExecutorService`（有界 `FixedThreadPool`）+ 隔离 `Agent` 实例；使用标准库 `concurrent.futures.ThreadPoolExecutor` 调度，并通过 `PluginManager(allowed_tools=...)` 实现清晰的白名单能力裁剪。
- **线程安全共享组件**：`EventBus`、`HookRegistry`、`SessionUsage` 与 `JsonlAuditLogger` 均使用 `threading.Lock`（类似 Java `ReentrantLock` / `synchronized`）保护多线程并发访问。

## 测试

```sh
# 零密钥单元测试（Stage 3 工具/沙箱/审批 + 官方 SDK 回环端到端 + Stage 4 会话/压缩 + Stage 5 事件/插件/Hook + Stage 6 MCP/SubAgent）
.venv/bin/python -m unittest -v

# 运行 Stage 6 离线演示
.venv/bin/python main.py

# 联调本机 Splash（或通过 LOCAL_BASE_URL / LOCAL_MODEL 指定的兼容本地服务）
SPLASH_TEST=1 .venv/bin/python -m unittest -v
```

测试套件包含 `test_agent.py`、`test_session.py`、`test_plugins_hooks.py` 与 `test_mcp_subagent.py`。
