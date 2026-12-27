import argparse
from http.client import HTTPException
import os
from pathlib import Path
import sys
import tempfile
from typing import Any

from agent import Agent, Call, Reply, TextCallback
from client import Client, PATHS
from tools import (
    ApprovalRequest,
    DECISION_ALLOW_ONCE,
    DECISION_ALLOW_SESSION,
    DECISION_DENY,
    RISK_EXEC,
    RISK_WRITE,
)

RECOVERABLE_ERRORS = (OSError, HTTPException, RuntimeError, ValueError, KeyError, IndexError, TypeError)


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
    """在临时目录运行离线演示：只读工具自动放行、write_file 批准执行、edit_file 拒绝后优雅收尾。"""
    with tempfile.TemporaryDirectory(prefix="agent-demo-") as tmp_dir:
        workspace = Path(tmp_dir)
        (workspace / "hello.txt").write_text("Hello, Stage 3!\n", encoding="utf-8")

        step = 0

        def demo_complete(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            nonlocal step
            step += 1
            if step == 1:
                calls = [
                    Call("demo-1", "list_files", {}),
                    Call("demo-2", "read_file", {"path": "hello.txt"}),
                ]
                return Reply("", calls, [{"role": "assistant", "content": "先查看目录与示例文件"}])
            if step == 2:
                calls = [
                    Call(
                        "demo-3",
                        "write_file",
                        {"path": "notes/summary.txt", "content": "Stage 3 demo\n"},
                    )
                ]
                return Reply("", calls, [{"role": "assistant", "content": "写入摘要文件"}])
            if step == 3:
                calls = [
                    Call(
                        "demo-4",
                        "edit_file",
                        {"path": "notes/summary.txt", "old_text": "demo", "new_text": "edited"},
                    )
                ]
                return Reply("", calls, [{"role": "assistant", "content": "尝试修改摘要文件"}])

            # 收集各步工具返回，展示模型在收到拒绝后仍可正常总结。
            tool_outputs = [m["content"] for m in history if m.get("role") == "tool"]
            summary = (
                f"只读工具自动完成（目录={tool_outputs[0]}，首行={tool_outputs[1]}）；"
                f"写入审批通过（{tool_outputs[2]}）；"
                f"编辑审批被拒绝（{tool_outputs[3]}），已保留原文件内容。"
            )
            return Reply(summary, [], [{"role": "assistant", "content": summary}])

        def demo_approver(request: ApprovalRequest) -> str:
            if request.tool_name == "write_file":
                print(f"离线审批 {risk_badge(request.risk)} {request.tool_name}: {request.summary} -> 允许本次")
                return DECISION_ALLOW_ONCE
            print(f"离线审批 {risk_badge(request.risk)} {request.tool_name}: {request.summary} -> 拒绝")
            return DECISION_DENY

        agent = Agent("chat", demo_complete, workspace_root=workspace, approver=demo_approver)
        answer = agent.send("请演示只读工具、写入审批与拒绝处理")
        print("离线演示 ·", answer)


def main() -> None:
    if not sys.argv[1:]:
        run_offline_demo()
        return
    parser = argparse.ArgumentParser()
    parser.add_argument("--local", choices=list(PATHS), nargs="?", const="chat")
    parser.add_argument("--interactive", action="store_true")
    parser.add_argument("--no-stream", action="store_true")
    parser.add_argument("--workspace", default=".", help="工作目录路径，限制所有文件与命令工具范围")
    parser.add_argument("--auto-approve", action="store_true", help="自动允许写入和命令工具（仅限受控环境）")
    parser.add_argument("question", nargs="*")
    args = parser.parse_args()
    protocol = args.local or os.getenv("AGENT_PROTOCOL", "anthropic")
    if protocol not in PATHS:
        parser.error("协议应为 chat、responses 或 anthropic")
    client = Client.configure(protocol, bool(args.local))
    approver = auto_approver if args.auto_approve else cli_approver
    agent = Agent(protocol, client.complete, workspace_root=args.workspace, approver=approver)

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
        f"多轮对话（{protocol}，工作目录：{agent.workspace_root}），"
        "/reset 清空上下文与会话授权，/exit 退出。"
    )
    while True:
        try:
            line = input("你> ").strip()
            if line == "/exit":
                break
            if line == "/reset":
                agent.reset()
                print("已清空上下文与会话授权。")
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
