"""命令行入口：无参数运行离线演示，带参数执行单轮问答。"""

import argparse
from http.client import HTTPException
import sys
from typing import Any

from agent import Agent, Call, Reply
from client import AnthropicClient

RECOVERABLE_ERRORS = (OSError, HTTPException, RuntimeError, ValueError, KeyError, IndexError, TypeError)


def demo_complete(messages: list[dict[str, Any]]) -> Reply:
    """模拟模型两步推理：第 1 步请求调用 command 工具，第 2 步根据工具结果作答。"""
    last = messages[-1]
    content = last["content"]
    if isinstance(content, list):
        version = content[0]["content"]
        answer = "Python 版本为 " + version
        return Reply(answer, [], [{"role": "assistant", "content": [{"type": "text", "text": answer}]}])
    call = Call("demo-1", "command", {"command": "runtime_version"})
    assistant_blocks = [{"type": "tool_use", "id": call.id, "name": call.name, "input": call.args}]
    return Reply("", [call], [{"role": "assistant", "content": assistant_blocks}])


def main() -> None:
    if not sys.argv[1:]:
        print("离线演示 ·", Agent(demo_complete).send("查询 Python 运行时版本"))
        return
    parser = argparse.ArgumentParser(description="第一阶段最小单轮 Python Coding Agent")
    parser.add_argument("--local", action="store_true", help="对接本机 Splash（http://127.0.0.1:18354/v1/messages）")
    parser.add_argument("question", nargs="+", help="单轮提问内容")
    args = parser.parse_args()
    client = AnthropicClient.configure(args.local)
    agent = Agent(client.complete)
    print(agent.send(" ".join(args.question)))


if __name__ == "__main__":
    try:
        main()
    except RECOVERABLE_ERRORS as exc:
        sys.exit(str(exc))
    except KeyboardInterrupt:
        sys.exit(130)
