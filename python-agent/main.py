import argparse
import os
from pathlib import Path
import sys
import tempfile
from typing import Any

from agent import Agent, AuditEvent, Call, JsonlAuditLogger, Reply, TextCallback, Usage
from client import Client, DEFAULT_MAX_RETRIES, DEFAULT_TIMEOUT, PROTOCOLS
from tools import (
    ApprovalRequest,
    DECISION_ALLOW_ONCE,
    DECISION_ALLOW_SESSION,
    DECISION_DENY,
    RISK_EXEC,
    RISK_WRITE,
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


def run_offline_demo() -> None:
    """在临时目录运行离线演示：只读放行、写入审批、拒绝处理、Token 统计与 JSONL 审计日志。"""
    with tempfile.TemporaryDirectory(prefix="agent-demo-") as tmp_dir:
        workspace = Path(tmp_dir)
        (workspace / "hello.txt").write_text("Hello, prod-sdk!\n", encoding="utf-8")
        audit_path = workspace / "audit.jsonl"
        audit_events: list[AuditEvent] = []
        file_logger = JsonlAuditLogger(audit_path)

        def combined_audit(event: AuditEvent) -> None:
            audit_events.append(event)
            file_logger(event)

        step = 0

        def demo_complete(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            nonlocal step
            step += 1
            if step == 1:
                calls = [
                    Call("demo-1", "list_files", {}),
                    Call("demo-2", "read_file", {"path": "hello.txt"}),
                ]
                return Reply(
                    "",
                    calls,
                    [{"role": "assistant", "content": "先查看目录与示例文件"}],
                    usage=Usage(120, 35),
                    duration_ms=42,
                )
            if step == 2:
                calls = [
                    Call(
                        "demo-3",
                        "write_file",
                        {"path": "notes/summary.txt", "content": "prod-sdk demo\n"},
                    )
                ]
                return Reply(
                    "",
                    calls,
                    [{"role": "assistant", "content": "写入摘要文件"}],
                    usage=Usage(180, 40),
                    duration_ms=55,
                )
            if step == 3:
                calls = [
                    Call(
                        "demo-4",
                        "edit_file",
                        {"path": "notes/summary.txt", "old_text": "demo", "new_text": "edited"},
                    )
                ]
                return Reply(
                    "",
                    calls,
                    [{"role": "assistant", "content": "尝试修改摘要文件"}],
                    usage=Usage(210, 38),
                    duration_ms=48,
                )

            tool_outputs = [m["content"] for m in history if m.get("role") == "tool"]
            summary = (
                f"只读工具自动完成（目录={tool_outputs[0]}，首行={tool_outputs[1]}）；"
                f"写入审批通过（{tool_outputs[2]}）；"
                f"编辑审批被拒绝（{tool_outputs[3]}），已保留原文件内容。"
            )
            return Reply(
                summary,
                [],
                [{"role": "assistant", "content": summary}],
                usage=Usage(240, 62),
                duration_ms=61,
            )

        def demo_approver(request: ApprovalRequest) -> str:
            if request.tool_name == "write_file":
                print(f"离线审批 {risk_badge(request.risk)} {request.tool_name}: {request.summary} -> 允许本次")
                return DECISION_ALLOW_ONCE
            print(f"离线审批 {risk_badge(request.risk)} {request.tool_name}: {request.summary} -> 拒绝")
            return DECISION_DENY

        agent = Agent(
            "chat",
            demo_complete,
            workspace_root=workspace,
            approver=demo_approver,
            audit_logger=combined_audit,
        )
        answer = agent.send("请演示只读工具、写入审批、拒绝处理与可观测性统计")
        print("离线演示 ·", answer)
        print("用量统计 ·", agent.usage.format_summary())
        decisions = ", ".join(f"{e.tool_name}={e.decision}" for e in audit_events)
        print(f"审计记录 · 共 {len(audit_events)} 条（{decisions}）")


def main() -> None:
    if not sys.argv[1:]:
        run_offline_demo()
        return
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
    parser.add_argument("question", nargs="*")
    args = parser.parse_args()
    if args.timeout <= 0:
        parser.error("--timeout 必须大于 0")
    if args.max_retries < 0:
        parser.error("--max-retries 不能小于 0")
    protocol = args.local or os.getenv("AGENT_PROTOCOL", "anthropic")
    if protocol not in PROTOCOLS:
        parser.error("协议应为 chat、responses 或 anthropic")
    client = Client.configure(
        protocol,
        bool(args.local),
        timeout=args.timeout,
        max_retries=args.max_retries,
        base_url=args.base_url or None,
        model=args.model or None,
    )
    approver = auto_approver if args.auto_approve else cli_approver
    audit_logger = JsonlAuditLogger(args.audit_log) if args.audit_log else None
    agent = Agent(
        protocol,
        client.complete,
        workspace_root=args.workspace,
        approver=approver,
        audit_logger=audit_logger,
    )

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
    print(
        f"多轮对话（{protocol}，模型：{client.model}，工作目录：{agent.workspace_root}），"
        "/usage 查看用量，/reset 清空上下文与授权，/exit 退出。"
    )
    while True:
        try:
            line = input("你> ").strip()
            if line == "/exit":
                break
            if line == "/usage":
                print("用量统计 ·", agent.usage.format_summary())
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
