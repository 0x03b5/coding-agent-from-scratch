import argparse
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import threading
from typing import Any

from acp import AcpServer, OPTION_ALLOW_ONCE
from agent import Agent, AuditEvent, Call, JsonlAuditLogger, Reply, TextCallback, Usage
from client import Client, DEFAULT_MAX_RETRIES, DEFAULT_TIMEOUT, PROTOCOLS
from events import EventBus, format_event_line
from hooks import HookRegistry, load_and_register_shell_hooks
from mcp import McpManager, McpServerConfig
from plugins import ConsoleTracerPlugin, PluginManager, register_default_plugins
from session import (
    DEFAULT_MAX_CONTEXT_TOKENS,
    SessionStore,
    validate_session_id,
)
from subagent import (
    DEFAULT_MAX_CONCURRENCY,
    MAX_ALLOWED_CONCURRENCY,
    SubAgentPlugin,
    SubAgentRunner,
    TaskScheduler,
)
from tools import (
    ApprovalRequest,
    DECISION_ALLOW_ONCE,
    DECISION_ALLOW_SESSION,
    DECISION_DENY,
    RISK_EXEC,
    RISK_WRITE,
    resolve_workspace_root,
)

RECOVERABLE_ERRORS = (OSError, RuntimeError, ValueError, KeyError, IndexError, TypeError)

# 离线演示用零依赖 stdio JSON-RPC 2.0 模拟 MCP 服务器脚本。
_OFFLINE_MOCK_MCP_SERVER = """import json
import sys

for raw in sys.stdin:
    line = raw.strip()
    if not line:
        continue
    req = json.loads(line)
    method = req.get("method", "")
    req_id = req.get("id")
    if req_id is None:
        continue
    if method == "initialize":
        result = {
            "protocolVersion": "2024-11-05",
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "offline-demo-mcp", "version": "0.6.0"},
        }
    elif method == "tools/list":
        result = {
            "tools": [
                {
                    "name": "word_count",
                    "description": "统计文本单词数与字符数（只读 MCP 工具）。",
                    "inputSchema": {
                        "type": "object",
                        "required": ["text"],
                        "properties": {"text": {"type": "string"}},
                        "additionalProperties": False,
                    },
                    "annotations": {"readOnlyHint": True},
                }
            ]
        }
    elif method == "tools/call":
        params = req.get("params") or {}
        tool_name = params.get("name", "")
        args = params.get("arguments") or {}
        if tool_name == "word_count":
            text = str(args.get("text", ""))
            words = [w for w in text.split() if w]
            result = {
                "content": [{"type": "text", "text": f"words={len(words)}, chars={len(text)}"}],
                "isError": False,
            }
        else:
            result = {"content": [{"type": "text", "text": f"unknown tool: {tool_name}"}], "isError": True}
    else:
        err_resp = {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": method}}
        sys.stdout.write(json.dumps(err_resp) + "\\n")
        sys.stdout.flush()
        continue
    sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": req_id, "result": result}) + "\\n")
    sys.stdout.flush()
"""


def risk_badge(risk: str) -> str:
    if risk == RISK_WRITE:
        return "[WRITE]"
    if risk == RISK_EXEC:
        return "[EXEC]"
    return f"[{risk.upper()}]"


def cli_approver(request: ApprovalRequest) -> str:
    """命令行交互式审批：展示风险等级与摘要，默认拒绝（fail-closed）。"""
    print(f"\n⚠️  权限审批 {risk_badge(request.risk)} {request.tool_name}: {request.summary}")
    try:
        answer = input("[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n): ").strip().lower()
    except EOFError:
        return DECISION_DENY
    if answer in ("y", "yes"):
        return DECISION_ALLOW_ONCE
    if answer in ("a", "all"):
        return DECISION_ALLOW_SESSION
    return DECISION_DENY


def auto_approver(request: ApprovalRequest) -> str:
    print(f"\n[auto-approve] {risk_badge(request.risk)} {request.tool_name}: {request.summary}")
    return DECISION_ALLOW_ONCE


def format_usage_line(agent: Agent) -> str:
    stats = agent.context_stats()
    percent = stats.usage_ratio * 100.0
    return (
        f"会话 {agent.session_id} | {agent.usage.format_summary()} | "
        f"上下文 ~{stats.estimated_tokens} / {stats.max_context_tokens} ({percent:.1f}%) | "
        f"压缩 {stats.compactions} 次"
    )


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser()
    parser.add_argument("--local", choices=list(PROTOCOLS), nargs="?", const="chat")
    parser.add_argument("--base-url", default="", help="模型服务 Base URL（优先于环境变量与默认值）")
    parser.add_argument("--model", default="", help="模型名称（优先于环境变量与默认值）")
    parser.add_argument("--interactive", action="store_true")
    parser.add_argument("--no-stream", action="store_true")
    parser.add_argument("--workspace", default=".", help="工作目录路径，限制所有文件与命令工具范围")
    parser.add_argument("--auto-approve", action="store_true", help="自动允许写入和命令工具（仅限受控环境）")
    parser.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT, help="单次模型请求超时秒数（默认 120）")
    parser.add_argument("--max-retries", type=int, default=DEFAULT_MAX_RETRIES, help="SDK 自动重试次数（默认 3）")
    parser.add_argument("--audit-log", default="", help="工具调用审计日志输出路径（JSONL 格式）")
    parser.add_argument("--session", default="", help="指定会话 ID（未指定时自动生成）")
    parser.add_argument("--session-dir", default="", help="会话存储目录（默认 <workspace>/.agent/sessions）")
    parser.add_argument("--resume", action="store_true", help="恢复历史会话（配合 --session 指定，或恢复最近会话）")
    parser.add_argument(
        "--max-context-tokens",
        type=int,
        default=DEFAULT_MAX_CONTEXT_TOKENS,
        help="上下文 Token 预算上限（默认 32000）",
    )
    parser.add_argument(
        "--hooks",
        default="",
        help="外部声明式 Shell Hook 配置文件路径（默认自动检测 <workspace>/.agent/hooks.json）",
    )
    parser.add_argument(
        "--trace-events",
        action="store_true",
        help="启用 console-tracer 插件，将生命周期事件实时打印到 stderr",
    )
    parser.add_argument(
        "--no-default-plugins",
        action="store_true",
        help="禁用默认内置插件（safety-guard 与 secret-redactor）",
    )
    parser.add_argument(
        "--mcp-config",
        default="",
        help="MCP 服务器 JSON 配置文件路径（默认自动检测 <workspace>/.agent/mcp.json）",
    )
    parser.add_argument(
        "--max-concurrency",
        type=int,
        default=DEFAULT_MAX_CONCURRENCY,
        help=f"SubAgent 并发任务上限（默认 {DEFAULT_MAX_CONCURRENCY}，最大 {MAX_ALLOWED_CONCURRENCY}）",
    )
    parser.add_argument(
        "--acp",
        action="store_true",
        help="以标准 ACP v1 (stdio JSON-RPC 2.0) 服务器模式运行，供外部客户端接入",
    )
    parser.add_argument("question", nargs="*")
    return parser


def _run_acp_loopback_demo(workspace: Path) -> None:
    """运行 Stage 7 ACP v1 回环演示：基于 os.pipe() 完整走通双向 JSON-RPC 2.0 协议。"""
    acp_dir = workspace / "acp-demo"
    acp_dir.mkdir(parents=True, exist_ok=True)
    acp_sessions = workspace / ".agent" / "acp-sessions"

    def acp_complete(history: list[dict[str, Any]], on_text: TextCallback | None) -> Reply:
        last = history[-1]
        if last.get("role") == "user":
            return Reply(
                "",
                [
                    Call(
                        "acp-write-1",
                        "write_file",
                        {"path": "acp-note.txt", "content": "Hello from Stage 7 ACP v1!\n"},
                    )
                ],
                [{"role": "assistant", "content": "准备写入 acp-note.txt"}],
                usage=Usage(80, 24),
                duration_ms=18,
            )
        tool_result = str(last.get("content", ""))
        chunks = ["ACP 写入完成：", tool_result]
        for chunk in chunks:
            if on_text is not None:
                on_text(chunk)
        full_text = "".join(chunks)
        return Reply(
            full_text,
            [],
            [{"role": "assistant", "content": full_text}],
            usage=Usage(90, 26),
            duration_ms=20,
        )

    c2s_r, c2s_w = os.pipe()
    s2c_r, s2c_w = os.pipe()
    server_in = os.fdopen(c2s_r, "r", encoding="utf-8", buffering=1)
    client_out = os.fdopen(c2s_w, "w", encoding="utf-8", buffering=1)
    client_in = os.fdopen(s2c_r, "r", encoding="utf-8", buffering=1)
    server_out = os.fdopen(s2c_w, "w", encoding="utf-8", buffering=1)

    server = AcpServer(
        input_stream=server_in,
        output_stream=server_out,
        protocol="chat",
        default_workspace=acp_dir,
        complete=acp_complete,
        model="offline-demo",
        session_dir=acp_sessions,
        log_stream=io.StringIO(),
    )
    thread = threading.Thread(target=server.serve_forever, name="acp-demo-server", daemon=True)
    thread.start()

    def send_frame(payload: dict[str, Any]) -> None:
        client_out.write(json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n")
        client_out.flush()

    def read_until_response(target_id: int) -> tuple[dict[str, Any], list[dict[str, Any]], int]:
        updates: list[dict[str, Any]] = []
        perm_count = 0
        for raw in client_in:
            msg = json.loads(raw)
            if msg.get("method") == "session/update":
                updates.append(msg["params"]["update"])
                continue
            if msg.get("method") == "session/request_permission":
                perm_count += 1
                send_frame(
                    {
                        "jsonrpc": "2.0",
                        "id": msg["id"],
                        "result": {"outcome": {"outcome": "selected", "optionId": OPTION_ALLOW_ONCE}},
                    }
                )
                continue
            if msg.get("id") == target_id:
                return msg, updates, perm_count
        raise RuntimeError(f"等待响应 id={target_id} 时流提前结束")

    try:
        send_frame({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}})
        init_resp, _, _ = read_until_response(1)
        info = init_resp["result"]["agentInfo"]

        send_frame({"jsonrpc": "2.0", "id": 2, "method": "session/new", "params": {"cwd": str(acp_dir)}})
        new_resp, _, _ = read_until_response(2)
        sid = new_resp["result"]["sessionId"]

        send_frame(
            {
                "jsonrpc": "2.0",
                "id": 3,
                "method": "session/prompt",
                "params": {
                    "sessionId": sid,
                    "prompt": [{"type": "text", "text": "请创建 acp-note.txt 文件"}],
                },
            }
        )
        prompt_resp, prompt_updates, perm_count = read_until_response(3)
        streamed_text = "".join(
            u["content"]["text"] for u in prompt_updates if u.get("sessionUpdate") == "agent_message_chunk"
        )
        update_kinds = [u.get("sessionUpdate", "") for u in prompt_updates]

        send_frame({"jsonrpc": "2.0", "id": 4, "method": "session/list", "params": {"cwd": str(acp_dir)}})
        list_resp, _, _ = read_until_response(4)
        listed_ids = [item["sessionId"] for item in list_resp["result"]["sessions"]]

        send_frame(
            {
                "jsonrpc": "2.0",
                "id": 5,
                "method": "session/load",
                "params": {"sessionId": sid, "cwd": str(acp_dir)},
            }
        )
        _, replay_updates, _ = read_until_response(5)

        send_frame({"jsonrpc": "2.0", "id": 6, "method": "session/close", "params": {"sessionId": sid}})
        read_until_response(6)

        print(
            f"ACP v1 回环演示 · initialize={info['name']}@{info['version']} (v{init_resp['result']['protocolVersion']}) | "
            f"session={sid}"
        )
        print(
            f"ACP prompt 流式与双向审批 · stopReason={prompt_resp['result']['stopReason']} | "
            f"request_permission={perm_count} 次 | updates={update_kinds} | 文本={streamed_text}"
        )
        print(
            f"ACP 会话管理 · session/list={len(listed_ids)} 条 | "
            f"session/load 回放={len(replay_updates)} 块 | session/close=ok"
        )
    finally:
        try:
            client_out.close()
        except OSError:
            pass
        thread.join(timeout=3.0)
        for handle in (client_in, server_in, server_out):
            try:
                handle.close()
            except OSError:
                pass


def run_offline_demo() -> None:
    """运行 Stage 7 离线演示：Stage 6 完整链路（MCP/Hook/SubAgent/会话压缩）+ Stage 7 ACP v1 回环演示。"""
    with tempfile.TemporaryDirectory(prefix="agent-demo-") as tmp_dir:
        workspace = Path(tmp_dir)
        (workspace / "hello.txt").write_text("Hello stage-6-mcp-subagent world!\n", encoding="utf-8")
        (workspace / "config.txt").write_text(
            "APP_ENV=demo\nAPI_KEY=sk-demo-9f8e7d6c5b4a\n",
            encoding="utf-8",
        )
        mock_server_script = workspace / ".mock_mcp_server.py"
        mock_server_script.write_text(_OFFLINE_MOCK_MCP_SERVER, encoding="utf-8")

        audit_path = workspace / "audit.jsonl"
        session_dir = workspace / ".agent" / "sessions"
        session_store = SessionStore(session_dir)
        audit_events: list[AuditEvent] = []
        file_logger = JsonlAuditLogger(audit_path)

        event_bus = EventBus(max_buffer_size=100)
        hook_registry = HookRegistry()
        plugin_manager = PluginManager(event_bus=event_bus, hook_registry=hook_registry)
        register_default_plugins(plugin_manager)
        mcp_manager = McpManager(workspace_root=workspace)

        def combined_audit(event: AuditEvent) -> None:
            audit_events.append(event)
            file_logger(event)

        def demo_complete(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            last = history[-1]
            # 1) 响应上下文压缩摘要请求
            if (
                len(history) == 1
                and last.get("role") == "user"
                and isinstance(last.get("content"), str)
                and "请将以下较早的对话历史压缩为简洁的中文摘要" in last["content"]
            ):
                summary = (
                    "已完成 MCP 工具 mcp__demo__word_count 真实 stdio 调用、config.txt 脱敏读取、"
                    "危险命令 safety-guard 拦截，以及 2 个并发只读 SubAgent 任务汇总。"
                )
                return Reply(
                    summary,
                    [],
                    [{"role": "assistant", "content": summary}],
                    usage=Usage(120, 46),
                    duration_ms=25,
                )

            # 2) 响应 SubAgent 隔离上下文内的两步调研/审查请求
            first_msg = str(history[0].get("content", ""))
            if first_msg.startswith("[子任务]"):
                if last.get("role") == "user":
                    target_file = "hello.txt" if "hello.txt" in first_msg else "notes/summary.txt"
                    return Reply(
                        "",
                        [Call(f"sub-call-{target_file}", "read_file", {"path": target_file})],
                        [{"role": "assistant", "content": f"读取 {target_file}"}],
                        usage=Usage(45, 16),
                        duration_ms=14,
                    )
                tool_text = " ".join(str(last.get("content", "")).splitlines())
                reply_text = f"子代理完成检查：{tool_text}"
                return Reply(
                    reply_text,
                    [],
                    [{"role": "assistant", "content": reply_text}],
                    usage=Usage(55, 22),
                    duration_ms=16,
                )

            # 3) 响应主 Agent 各轮请求
            if last.get("role") == "user":
                question = str(last.get("content", ""))
                if "检查配置" in question:
                    calls = [
                        Call("demo-1", "list_files", {}),
                        Call("demo-2", "read_file", {"path": "config.txt"}),
                        Call("demo-mcp-1", "mcp__demo__word_count", {"text": "Hello stage-6 MCP world"}),
                    ]
                    return Reply(
                        "",
                        calls,
                        [{"role": "assistant", "content": "读取 config.txt 并调用 MCP word_count"}],
                        usage=Usage(130, 38),
                        duration_ms=36,
                    )
                if "危险命令" in question:
                    calls = [
                        Call("demo-3", "shell", {"command": "rm -rf /"}),
                        Call(
                            "demo-4",
                            "write_file",
                            {"path": "notes/summary.txt", "content": "stage-6 demo ok\n"},
                        ),
                    ]
                    return Reply(
                        "",
                        calls,
                        [{"role": "assistant", "content": "测试高危命令拦截并写入安全摘要"}],
                        usage=Usage(185, 46),
                        duration_ms=48,
                    )
                if "并发子代理" in question:
                    calls = [
                        Call(
                            "demo-sub-1",
                            "run_parallel_tasks",
                            {
                                "tasks": [
                                    {"prompt": "[子任务] 调研 hello.txt 内容", "role": "research"},
                                    {"prompt": "[子任务] 审查 notes/summary.txt 内容", "role": "reviewer"},
                                ],
                                "max_concurrency": 2,
                            },
                        )
                    ]
                    return Reply(
                        "",
                        calls,
                        [{"role": "assistant", "content": "并行分派 2 个只读 SubAgent 检查工作区"}],
                        usage=Usage(160, 42),
                        duration_ms=30,
                    )
                reply_text = f"恢复后继续对话成功：当前已恢复历史 {len(history) - 1} 条消息。"
                return Reply(
                    reply_text,
                    [],
                    [{"role": "assistant", "content": reply_text}],
                    usage=Usage(220, 36),
                    duration_ms=34,
                )

            tool_outputs = [str(m.get("content", "")) for m in history if m.get("role") == "tool"]
            if len(tool_outputs) == 3:
                sanitized_cfg = " | ".join(tool_outputs[1].splitlines())
                mcp_result = tool_outputs[2]
                reply_text = f"config.txt 已脱敏（{sanitized_cfg}）；MCP word_count 返回：{mcp_result}。"
                return Reply(
                    reply_text,
                    [],
                    [{"role": "assistant", "content": reply_text}],
                    usage=Usage(155, 35),
                    duration_ms=32,
                )
            if len(tool_outputs) == 5:
                reply_text = f"高危命令已被 Hook 拦截（{tool_outputs[-2]}）；安全写入已完成（{tool_outputs[-1]}）。"
                return Reply(
                    reply_text,
                    [],
                    [{"role": "assistant", "content": reply_text}],
                    usage=Usage(210, 48),
                    duration_ms=44,
                )
            parallel_payload = json.loads(tool_outputs[-1])
            summary_items = [
                f"{item['role']}={item['output']}" for item in parallel_payload.get("results", [])
            ]
            reply_text = (
                f"并发 SubAgent 完成（成功 {parallel_payload.get('succeeded')}/{parallel_payload.get('total')}）："
                + " ; ".join(summary_items)
            )
            return Reply(
                reply_text,
                [],
                [{"role": "assistant", "content": reply_text}],
                usage=Usage(190, 44),
                duration_ms=35,
            )

        def demo_approver(request: ApprovalRequest) -> str:
            print(f"离线审批 {risk_badge(request.risk)} {request.tool_name}: {request.summary} -> 允许本次")
            return DECISION_ALLOW_ONCE

        try:
            # 1) 启动临时 Python mock MCP stdio 服务器并自动注册工具到 PluginManager
            mcp_cfg = McpServerConfig(
                name="demo",
                command=sys.executable,
                args=[str(mock_server_script)],
                timeout_seconds=10.0,
            )
            mcp_manager.connect_server(mcp_cfg, plugin_manager)

            first_agent = Agent(
                "chat",
                demo_complete,
                workspace_root=workspace,
                approver=demo_approver,
                audit_logger=combined_audit,
                model="offline-demo",
                session_id="demo-session",
                session_store=session_store,
                plugin_manager=plugin_manager,
            )
            # 2) 注册 SubAgent 编排插件（delegate_task + run_parallel_tasks）
            runner = SubAgentRunner.from_agent(first_agent)
            scheduler = TaskScheduler(runner, max_concurrency=2)
            plugin_manager.register(SubAgentPlugin(scheduler))

            print("第 1 轮 ·", first_agent.send("请检查配置文件 config.txt 并调用 MCP 统计词数"))
            print("第 2 轮 ·", first_agent.send("请演示危险命令拦截并写入摘要文件"))
            print("第 3 轮 ·", first_agent.send("请使用并发子代理检查工作区文件"))
            saved_path = first_agent.save_session()
            print(f"会话持久化 · 已保存到 {saved_path.name}（磁盘会话数：{len(session_store.list_sessions())}）")

            resumed_agent = Agent(
                "chat",
                demo_complete,
                workspace_root=workspace,
                approver=demo_approver,
                audit_logger=combined_audit,
                model="offline-demo",
                session_store=session_store,
                plugin_manager=plugin_manager,
            )
            loaded = resumed_agent.resume_latest()
            assert loaded is not None
            print(f"会话恢复 · 新 Agent 已恢复 {loaded.session_id}（恢复消息 {len(resumed_agent.history)} 条）")
            print("第 4 轮 ·", resumed_agent.send("恢复后请继续汇报进度"))

            comp = resumed_agent.compact()
            mode = "回退摘要" if comp.used_fallback else "模型摘要"
            print(
                f"上下文压缩 · {mode}：消息 {comp.before_messages} -> {comp.after_messages}，"
                f"估算 Token ~{comp.before_tokens} -> ~{comp.after_tokens}"
                f"（压缩 {comp.summarized_turns} 轮，保留最近 {comp.kept_turns} 轮）"
            )
            print("MCP 连接状态（/mcp）·")
            for line in mcp_manager.format_status_lines():
                print("  " + line)
            print("SubAgent 任务记录（/tasks）·")
            for line in scheduler.format_tasks_lines():
                print("  " + line)
            print("已加载插件（/plugins）·")
            for line in plugin_manager.format_plugins_lines():
                print("  " + line)
            recent = event_bus.recent_events(limit=60)
            print(f"事件时间线（共记录 {len(recent)} 条）·")
            for item in recent:
                print(f"  [{item.timestamp}] {format_event_line(item)}")
            print("用量统计（/usage）·", format_usage_line(resumed_agent))
            decisions = ", ".join(f"{e.tool_name}={e.decision}" for e in audit_events)
            print(f"审计记录 · 共 {len(audit_events)} 条（{decisions}）")
            _run_acp_loopback_demo(workspace)
        finally:
            mcp_manager.close_all()


def main() -> None:
    if not sys.argv[1:]:
        run_offline_demo()
        return
    parser = build_arg_parser()
    args = parser.parse_args()

    if args.timeout <= 0:
        parser.error("--timeout 必须大于 0")
    if args.max_retries < 0:
        parser.error("--max-retries 不能小于 0")
    if args.max_context_tokens <= 0:
        parser.error("--max-context-tokens 必须大于 0")
    if args.max_concurrency < 1 or args.max_concurrency > MAX_ALLOWED_CONCURRENCY:
        parser.error(f"--max-concurrency 必须在 1 到 {MAX_ALLOWED_CONCURRENCY} 之间")
    if args.session:
        try:
            validate_session_id(args.session)
        except ValueError as exc:
            parser.error(str(exc))

    protocol = args.local or os.getenv("AGENT_PROTOCOL", "anthropic")
    if protocol not in PROTOCOLS:
        parser.error("协议应为 chat、responses 或 anthropic")

    workspace_root = resolve_workspace_root(args.workspace)
    if args.acp:
        # 提前校验模型连接配置，缺失 API Key 时立即在 stderr 报错退出，不污染 stdout。
        probe_client = Client.configure(
            protocol,
            bool(args.local),
            timeout=args.timeout,
            max_retries=args.max_retries,
            base_url=args.base_url or None,
            model=args.model or None,
        )

        def build_session_complete(
            session_plugins: PluginManager,
            _session_cwd: Path,
        ) -> tuple[Any, Client, str]:
            session_client = Client.configure(
                protocol,
                bool(args.local),
                timeout=args.timeout,
                max_retries=args.max_retries,
                base_url=args.base_url or None,
                model=args.model or None,
                tool_provider=session_plugins.all_tool_specs,
            )
            return session_client.complete, session_client, session_client.model

        audit_logger = JsonlAuditLogger(args.audit_log) if args.audit_log else None
        print(
            f"[acp] Python Coding Agent ACP v1 server ready "
            f"(protocol={protocol}, model={probe_client.model}, workspace={workspace_root})",
            file=sys.stderr,
            flush=True,
        )
        acp_server = AcpServer(
            input_stream=sys.stdin,
            output_stream=sys.stdout,
            protocol=protocol,
            default_workspace=workspace_root,
            complete_factory=build_session_complete,
            model=probe_client.model,
            session_dir=args.session_dir or None,
            auto_approve=args.auto_approve,
            audit_logger=audit_logger,
            max_context_tokens=args.max_context_tokens,
            max_concurrency=args.max_concurrency,
            no_default_plugins=args.no_default_plugins,
            trace_events=args.trace_events,
            hooks_path=args.hooks or None,
            mcp_config_path=args.mcp_config or None,
            log_stream=sys.stderr,
        )
        acp_server.serve_forever()
        return

    event_bus = EventBus()
    hook_registry = HookRegistry()
    plugin_manager = PluginManager(event_bus=event_bus, hook_registry=hook_registry)
    if not args.no_default_plugins:
        register_default_plugins(plugin_manager)
    if args.trace_events:
        plugin_manager.register(ConsoleTracerPlugin())
    loaded_hooks_file, shell_hook_count = load_and_register_shell_hooks(
        hook_registry,
        workspace_root,
        hooks_path=args.hooks or None,
    )

    mcp_manager = McpManager(workspace_root=workspace_root)
    try:
        loaded_mcp_file, mcp_tools = mcp_manager.load_and_connect(
            plugin_manager,
            config_path=args.mcp_config or None,
        )

        client = Client.configure(
            protocol,
            bool(args.local),
            timeout=args.timeout,
            max_retries=args.max_retries,
            base_url=args.base_url or None,
            model=args.model or None,
            tool_provider=plugin_manager.all_tool_specs,
        )
        session_dir = Path(args.session_dir) if args.session_dir else (workspace_root / ".agent" / "sessions")
        session_store = SessionStore(session_dir)
        approver = auto_approver if args.auto_approve else cli_approver
        audit_logger = JsonlAuditLogger(args.audit_log) if args.audit_log else None
        agent = Agent(
            protocol,
            client.complete,
            workspace_root=workspace_root,
            approver=approver,
            audit_logger=audit_logger,
            model=client.model,
            session_id=args.session or None,
            session_store=session_store,
            max_context_tokens=args.max_context_tokens,
            plugin_manager=plugin_manager,
        )
        subagent_runner = SubAgentRunner.from_agent(agent, client=client)
        task_scheduler = TaskScheduler(subagent_runner, max_concurrency=args.max_concurrency)
        plugin_manager.register(SubAgentPlugin(task_scheduler))

        if args.resume:
            if args.session:
                loaded = agent.load_session(args.session)
                print(f"已恢复会话：{loaded.session_id}（消息 {len(loaded.history)} 条，压缩 {loaded.compactions} 次）")
            else:
                loaded = agent.resume_latest()
                if loaded is not None:
                    print(
                        f"已恢复最近会话：{loaded.session_id}"
                        f"（消息 {len(loaded.history)} 条，压缩 {loaded.compactions} 次）"
                    )
                else:
                    print(f"未找到可恢复的历史会话，已新建会话：{agent.session_id}")

        def print_part(part: str) -> None:
            print(part, end="", flush=True)

        def ask(question: str) -> None:
            print("助手> ", end="", flush=True)
            if args.no_stream:
                print(agent.send(question))
            else:
                agent.send(question, print_part)
                print()

        if args.question:
            ask(" ".join(args.question))
            if not args.interactive:
                return

        hooks_note = (
            f"，外部 Hook：{shell_hook_count} 条（{loaded_hooks_file}）" if loaded_hooks_file is not None else ""
        )
        mcp_note = (
            f"，MCP：{len(mcp_manager.list_servers())} 服务 / {len(mcp_tools)} 工具"
            if loaded_mcp_file is not None
            else ""
        )
        print(
            f"多轮对话（{protocol}，模型：{client.model}，会话：{agent.session_id}，"
            f"工作目录：{agent.workspace_root}，插件：{len(plugin_manager.list_plugins())} 个"
            f"{hooks_note}{mcp_note}，SubAgent 并发上限：{task_scheduler.max_concurrency}）\n"
            "命令：/usage /sessions /save /load <id> /compact /plugins /events /mcp /tasks /reset /exit"
        )
        while True:
            try:
                line = input("你> ").strip()
                if line == "/exit":
                    break
                if line == "/usage":
                    print("用量统计 ·", format_usage_line(agent))
                elif line == "/mcp":
                    for mcp_line in mcp_manager.format_status_lines():
                        print(mcp_line)
                elif line == "/tasks" or line.startswith("/tasks "):
                    raw_limit = line[len("/tasks") :].strip()
                    limit = 20
                    if raw_limit:
                        if not raw_limit.isdigit() or int(raw_limit) <= 0:
                            print("用法：/tasks [正整数条数，默认 20]")
                            continue
                        limit = int(raw_limit)
                    for task_line in task_scheduler.format_tasks_lines(limit=limit):
                        print(task_line)
                elif line == "/plugins":
                    for plugin_line in plugin_manager.format_plugins_lines():
                        print(plugin_line)
                    print(
                        f"Hook 管道：before_tool={hook_registry.before_tool_count}，"
                        f"after_tool={hook_registry.after_tool_count}"
                        + (f"（外部配置：{loaded_hooks_file}）" if loaded_hooks_file is not None else "")
                    )
                elif line == "/events" or line.startswith("/events "):
                    raw_limit = line[len("/events") :].strip()
                    limit = 20
                    if raw_limit:
                        if not raw_limit.isdigit() or int(raw_limit) <= 0:
                            print("用法：/events [正整数条数，默认 20]")
                            continue
                        limit = int(raw_limit)
                    recent = event_bus.recent_events(limit=limit)
                    if not recent:
                        print("暂无已记录的生命周期事件。")
                    else:
                        for item in recent:
                            print(f"[{item.timestamp}] {format_event_line(item)}")
                elif line == "/sessions":
                    sessions = session_store.list_sessions()
                    if not sessions:
                        print("暂无已保存的会话。")
                    else:
                        for item in sessions:
                            marker = "*" if item.session_id == agent.session_id else " "
                            print(
                                f"{marker} {item.session_id} | {item.protocol} | {item.model or '-'} | "
                                f"消息 {item.message_count} | ~{item.estimated_tokens} tok | "
                                f"压缩 {item.compactions} | {item.updated_at}"
                            )
                elif line == "/save":
                    saved = agent.save_session()
                    print(f"已保存会话 {agent.session_id} -> {saved}")
                elif line == "/load" or line.startswith("/load "):
                    target_id = line[len("/load") :].strip()
                    if not target_id:
                        print("用法：/load <session_id>")
                    else:
                        loaded = agent.load_session(target_id)
                        print(
                            f"已加载会话 {loaded.session_id}"
                            f"（消息 {len(loaded.history)} 条，压缩 {loaded.compactions} 次，已清空本会话工具授权）"
                        )
                elif line == "/compact":
                    result = agent.compact()
                    if result.compacted:
                        mode = "回退摘要" if result.used_fallback else "模型摘要"
                        print(
                            f"上下文压缩完成（{mode}）：消息 {result.before_messages} -> {result.after_messages}，"
                            f"估算 Token ~{result.before_tokens} -> ~{result.after_tokens}"
                            f"（压缩 {result.summarized_turns} 轮，保留最近 {result.kept_turns} 轮）"
                        )
                    else:
                        print(
                            f"无需压缩：当前轮次不足（保留最近 {agent.keep_recent_turns} 轮），"
                            f"消息 {result.before_messages} 条，估算 ~{result.before_tokens} tokens。"
                        )
                elif line == "/reset":
                    agent.reset()
                    print("已清空上下文、会话授权与用量统计。")
                elif line:
                    ask(line)
            except EOFError:
                break
            except RECOVERABLE_ERRORS as error:
                print(f"\n本轮未保存：{error}", file=sys.stderr)
    finally:
        mcp_manager.close_all()


if __name__ == "__main__":
    try:
        main()
    except RECOVERABLE_ERRORS as exc:
        sys.exit(str(exc))
    except KeyboardInterrupt:
        sys.exit(130)
