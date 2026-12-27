import argparse
import os
from pathlib import Path
import sys
import tempfile
from typing import Any

from agent import Agent, AuditEvent, Call, JsonlAuditLogger, Reply, TextCallback, Usage
from client import Client, DEFAULT_MAX_RETRIES, DEFAULT_TIMEOUT, PROTOCOLS
from events import EventBus, format_event_line
from hooks import HookRegistry, load_and_register_shell_hooks
from plugins import ConsoleTracerPlugin, PluginManager, register_default_plugins
from session import (
    DEFAULT_MAX_CONTEXT_TOKENS,
    SessionStore,
    validate_session_id,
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
    parser.add_argument("question", nargs="*")
    return parser


def run_offline_demo() -> None:
    """运行 Stage 5 离线演示：脱敏插件 + 安全拦截 Hook -> 持久化/恢复 -> 上下文压缩 -> 插件与事件时间线。"""
    with tempfile.TemporaryDirectory(prefix="agent-demo-") as tmp_dir:
        workspace = Path(tmp_dir)
        (workspace / "hello.txt").write_text("Hello, stage-5-events-hooks!\n", encoding="utf-8")
        (workspace / "config.txt").write_text(
            "APP_ENV=demo\nAPI_KEY=sk-demo-9f8e7d6c5b4a\n",
            encoding="utf-8",
        )
        audit_path = workspace / "audit.jsonl"
        session_dir = workspace / ".agent" / "sessions"
        session_store = SessionStore(session_dir)
        audit_events: list[AuditEvent] = []
        file_logger = JsonlAuditLogger(audit_path)

        event_bus = EventBus()
        hook_registry = HookRegistry()
        plugin_manager = PluginManager(event_bus=event_bus, hook_registry=hook_registry)
        register_default_plugins(plugin_manager)

        def combined_audit(event: AuditEvent) -> None:
            audit_events.append(event)
            file_logger(event)

        def demo_complete(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            last = history[-1]
            # 响应上下文压缩摘要请求
            if (
                len(history) == 1
                and last.get("role") == "user"
                and isinstance(last.get("content"), str)
                and "请将以下较早的对话历史压缩为简洁的中文摘要" in last["content"]
            ):
                summary = (
                    "已读取 config.txt（其中的密钥已由 secret-redactor 脱敏为 [REDACTED]），"
                    "危险命令 rm -rf / 已被 safety-guard Hook 在执行前拦截，notes/summary.txt 写入成功。"
                )
                return Reply(
                    summary,
                    [],
                    [{"role": "assistant", "content": summary}],
                    usage=Usage(115, 45),
                    duration_ms=26,
                )

            if last.get("role") == "user":
                question = str(last.get("content", ""))
                if "检查配置" in question:
                    calls = [
                        Call("demo-1", "list_files", {}),
                        Call("demo-2", "read_file", {"path": "config.txt"}),
                    ]
                    return Reply(
                        "",
                        calls,
                        [{"role": "assistant", "content": "查看工作目录并读取 config.txt"}],
                        usage=Usage(125, 34),
                        duration_ms=38,
                    )
                if "危险命令" in question:
                    calls = [
                        Call("demo-3", "shell", {"command": "rm -rf /"}),
                        Call(
                            "demo-4",
                            "write_file",
                            {"path": "notes/summary.txt", "content": "stage-5 demo ok\n"},
                        ),
                    ]
                    return Reply(
                        "",
                        calls,
                        [{"role": "assistant", "content": "测试高危命令拦截并写入安全摘要"}],
                        usage=Usage(185, 46),
                        duration_ms=50,
                    )
                if "确认状态" in question:
                    reply_text = "安全护栏与密钥脱敏均正常工作，notes/summary.txt 已就绪。"
                    return Reply(
                        reply_text,
                        [],
                        [{"role": "assistant", "content": reply_text}],
                        usage=Usage(195, 29),
                        duration_ms=32,
                    )
                reply_text = f"恢复后继续对话成功：当前已恢复历史 {len(history) - 1} 条消息。"
                return Reply(
                    reply_text,
                    [],
                    [{"role": "assistant", "content": reply_text}],
                    usage=Usage(220, 36),
                    duration_ms=37,
                )

            tool_outputs = [str(m.get("content", "")) for m in history if m.get("role") == "tool"]
            if len(tool_outputs) == 2:
                sanitized_cfg = " | ".join(tool_outputs[1].splitlines())
                reply_text = f"读取 config.txt 已自动脱敏（{sanitized_cfg}）。"
                return Reply(
                    reply_text,
                    [],
                    [{"role": "assistant", "content": reply_text}],
                    usage=Usage(150, 33),
                    duration_ms=35,
                )
            reply_text = f"高危命令已被 Hook 拦截（{tool_outputs[-2]}）；安全写入已完成（{tool_outputs[-1]}）。"
            return Reply(
                reply_text,
                [],
                [{"role": "assistant", "content": reply_text}],
                usage=Usage(210, 48),
                duration_ms=46,
            )

        def demo_approver(request: ApprovalRequest) -> str:
            print(f"离线审批 {risk_badge(request.risk)} {request.tool_name}: {request.summary} -> 允许本次")
            return DECISION_ALLOW_ONCE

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
        print("第 1 轮 ·", first_agent.send("请检查配置文件 config.txt"))
        print("第 2 轮 ·", first_agent.send("请演示危险命令拦截并写入摘要文件"))
        print("第 3 轮 ·", first_agent.send("请确认状态"))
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
        print("已加载插件（/plugins）·")
        for line in plugin_manager.format_plugins_lines():
            print("  " + line)
        recent = event_bus.recent_events(limit=30)
        print(f"事件时间线（共记录 {len(recent)} 条）·")
        for item in recent:
            print(f"  [{item.timestamp}] {format_event_line(item)}")
        print("用量统计 ·", format_usage_line(resumed_agent))
        decisions = ", ".join(f"{e.tool_name}={e.decision}" for e in audit_events)
        print(f"审计记录 · 共 {len(audit_events)} 条（{decisions}）")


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
    if args.session:
        try:
            validate_session_id(args.session)
        except ValueError as exc:
            parser.error(str(exc))

    protocol = args.local or os.getenv("AGENT_PROTOCOL", "anthropic")
    if protocol not in PROTOCOLS:
        parser.error("协议应为 chat、responses 或 anthropic")

    workspace_root = resolve_workspace_root(args.workspace)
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
    print(
        f"多轮对话（{protocol}，模型：{client.model}，会话：{agent.session_id}，"
        f"工作目录：{agent.workspace_root}，插件：{len(plugin_manager.list_plugins())} 个{hooks_note}）\n"
        "命令：/usage /sessions /save /load <id> /compact /plugins /events /reset /exit"
    )
    while True:
        try:
            line = input("你> ").strip()
            if line == "/exit":
                break
            if line == "/usage":
                print("用量统计 ·", format_usage_line(agent))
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


if __name__ == "__main__":
    try:
        main()
    except RECOVERABLE_ERRORS as exc:
        sys.exit(str(exc))
    except KeyboardInterrupt:
        sys.exit(130)
