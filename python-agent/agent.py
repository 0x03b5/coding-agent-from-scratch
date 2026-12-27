"""一次 send 是一轮用户对话；一次推理可以要求执行多个工具。"""

from collections.abc import Callable
import os
import platform
from typing import Any

SYSTEM = (
    "你是编程助手。查询本机信息时必须调用 command 工具。"
    "查询运行时版本时传入 command=runtime_version，按工具返回的完整版本回答，不要猜测。"
)
SCHEMA: dict[str, Any] = {
    "type": "object",
    "required": ["command"],
    "additionalProperties": False,
    "properties": {
        "command": {"type": "string", "enum": ["list_files", "runtime_version"]},
    },
}
DESCRIPTION = "list_files 列出当前目录最多 50 个非隐藏条目；runtime_version 查询 Python 版本。"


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
        # 保留每种协议原生的助手消息，尤其是工具 ID 和推理签名。
        self.items = items

    def __repr__(self) -> str:
        return f"Reply(text={self.text!r}, calls={self.calls!r}, items={self.items!r})"

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, Reply):
            return NotImplemented
        return self.text == other.text and self.calls == other.calls and self.items == other.items


# 类似 Java 的 Consumer<String>，流式输出时每收到一段文本就回调一次。
TextCallback = Callable[[str], None]
# 类似 Java 的函数式接口 LlmClient.chat(history, onText) -> Reply。
CompleteFn = Callable[[list[dict[str, Any]], TextCallback | None], Reply]


def execute(call: Call) -> tuple[str, bool]:
    """只允许固定操作，任何模型输入均不进入 shell。"""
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


def tool_results(protocol: str, calls: list[Call]) -> list[dict[str, Any]]:
    items: list[dict[str, Any]] = []
    for call in calls:
        text, error = execute(call)
        if protocol == "chat":
            items.append({"role": "tool", "tool_call_id": call.id, "content": text})
        elif protocol == "responses":
            items.append({"type": "function_call_output", "call_id": call.id, "output": text})
        else:
            items.append({"type": "tool_result", "tool_use_id": call.id, "content": text, "is_error": error})
    if protocol == "anthropic":
        return [{"role": "user", "content": items}]
    return items


class Agent:
    def __init__(self, protocol: str, complete: CompleteFn):
        self.protocol = protocol
        self.complete = complete
        self.history: list[dict[str, Any]] = []

    def reset(self) -> None:
        self.history.clear()

    def send(self, question: str, on_text: TextCallback | None = None) -> str:
        if not question.strip():
            raise ValueError("问题不能为空")
        pending = self.history.copy()
        pending.append({"role": "user", "content": question})
        for step in range(8):
            # complete 对应 Java 的 LlmClient.chat，on_text 对应 Consumer<String>。
            reply = self.complete(pending, on_text)
            pending.extend(reply.items)
            if not reply.calls:
                if not reply.text.strip():
                    raise ValueError("模型回复为空")
                self.history = pending  # 成功后才提交本轮历史
                return reply.text
            if step == 7:
                break
            # extend 相当于 Java 的 addAll，下一次推理会看到这些工具结果。
            pending.extend(tool_results(self.protocol, reply.calls))
        raise RuntimeError("已达到 8 次模型调用上限")
