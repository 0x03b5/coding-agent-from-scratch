import argparse
from http.client import HTTPException
import os
import sys
from typing import Any

from agent import Agent, Call, Reply, TextCallback
from client import Client, PATHS

RECOVERABLE_ERRORS = (OSError, HTTPException, RuntimeError, ValueError, KeyError, IndexError, TypeError)


def demo(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
    last = history[-1]
    if last["role"] == "tool":
        return Reply("Python 版本为 " + last["content"], [], [{"role": "assistant", "content": last["content"]}])
    call = Call("demo", "command", {"command": "runtime_version"})
    return Reply("", [call], [{"role": "assistant", "content": "查询版本"}])


def main() -> None:
    if not sys.argv[1:]:
        print("离线演示 ·", Agent("chat", demo).send("查询版本"))
        return
    parser = argparse.ArgumentParser()
    parser.add_argument("--local", choices=list(PATHS), nargs="?", const="chat")
    parser.add_argument("--interactive", action="store_true")
    parser.add_argument("--no-stream", action="store_true")
    parser.add_argument("question", nargs="*")
    args = parser.parse_args()
    protocol = args.local or os.getenv("AGENT_PROTOCOL", "anthropic")
    if protocol not in PATHS:
        parser.error("协议应为 chat、responses 或 anthropic")
    client = Client.configure(protocol, bool(args.local))
    agent = Agent(protocol, client.complete)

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
    print(f"多轮对话（{protocol}），/reset 清空上下文，/exit 退出。")
    while True:
        try:
            line = input("你> ").strip()
            if line == "/exit":
                break
            if line == "/reset":
                agent.reset()
                print("已清空上下文。")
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
