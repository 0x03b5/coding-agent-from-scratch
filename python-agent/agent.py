"""第一阶段最小单轮 Agent Loop：一次 send 只处理一个问题，最多循环 8 次模型调用。"""

from collections.abc import Callable
import os
import platform
from typing import Any

MAX_STEPS = 8
SYSTEM = (
    "你是编程助手。查询本机信息时必须调用 command 工具。"
    "查询运行时版本时传入 command=runtime_version，按工具返回的完整版本回答，不要猜测。"
)
DESCRIPTION = "list_files 列出当前目录最多 50 个非隐藏条目；runtime_version 查询 Python 版本。"
SCHEMA: dict[str, Any] = {
    "type": "object",
    "required": ["command"],
    "additionalProperties": False,
    "properties": {
        "command": {"type": "string", "enum": ["list_files", "runtime_version"]},
    },
}


class Call:
    """模型发起的一次工具调用请求，显式写出 __init__ 方便对照 Java 构造方法。"""

    def __init__(self, call_id: str, name: str, args: dict[str, Any]) -> None:
        # 形参用 call_id 避免遮蔽 Python 内置函数 id()，字段名仍保持 self.id。
        self.id = call_id
        self.name = name
        self.args = args

    def __repr__(self) -> str:
        return f"Call(id={self.id!r}, name={self.name!r}, args={self.args!r})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, Call):
            return NotImplemented
        return self.id == other.id and self.name == other.name and self.args == other.args


class Reply:
    """单次模型调用的结构化结果。"""

    def __init__(self, text: str, calls: list[Call], items: list[dict[str, Any]]) -> None:
        self.text = text
        self.calls = calls
        # 保留 Anthropic 原生 assistant 消息块，确保下一轮回填 tool_result 时 ID 能对齐。
        self.items = items

    def __repr__(self) -> str:
        return f"Reply(text={self.text!r}, calls={self.calls!r}, items={self.items!r})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, Reply):
            return NotImplemented
        return self.text == other.text and self.calls == other.calls and self.items == other.items


# 类似 Java 的函数式接口 LlmClient.complete(messages) -> Reply。
CompleteFn = Callable[[list[dict[str, Any]]], Reply]


def execute(call: Call) -> tuple[str, bool]:
    """只允许两项固定只读操作，任何模型输入都不会进入 shell。"""
    if call.name != "command" or not isinstance(call.args, dict) or set(call.args) != {"command"}:
        return "未知工具或参数无效", True
    match call.args["command"]:
        case "runtime_version":
            return platform.python_version(), False
        case "list_files":
            try:
                names: list[str] = []
                with os.scandir(".") as entries:
                    for entry in entries:
                        if not entry.name.startswith("."):
                            names.append(entry.name)
                            if len(names) == 50:
                                break
                names.sort()
                return ", ".join(names) if names else "（空目录）", False
            except OSError:
                return "读取目录失败", True
        case _:
            return "不支持的 command", True


def tool_results(calls: list[Call]) -> dict[str, Any]:
    """依次执行本轮模型请求的全部工具，拼装为 Anthropic 协议的 tool_result 用户消息。"""
    blocks: list[dict[str, Any]] = []
    for call in calls:
        text, is_error = execute(call)
        blocks.append(
            {
                "type": "tool_result",
                "tool_use_id": call.id,
                "content": text,
                "is_error": is_error,
            }
        )
    return {"role": "user", "content": blocks}


class Agent:
    """最小单轮 Agent：每次 send 创建全新 messages，不保留跨轮记忆。"""

    def __init__(self, complete: CompleteFn) -> None:
        self.complete = complete

    def send(self, question: str) -> str:
        if not question.strip():
            raise ValueError("问题不能为空")
        messages: list[dict[str, Any]] = [{"role": "user", "content": question}]
        for step in range(MAX_STEPS):
            reply = self.complete(messages)
            # extend 相当于 Java List.addAll，把助手回复原文（含 tool_use 块）追加到上下文。
            messages.extend(reply.items)
            if not reply.calls:
                if not reply.text.strip():
                    raise ValueError("模型回复为空")
                return reply.text
            if step == MAX_STEPS - 1:
                break
            # 回填全部工具执行结果，进入下一次推理。
            messages.append(tool_results(reply.calls))
        raise RuntimeError(f"已达到 {MAX_STEPS} 次模型调用上限")
