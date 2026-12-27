"""一次 send 是一轮用户对话；一次推理可以要求执行多个工具，并按风险级别进行审批。"""

from collections.abc import Callable
from pathlib import Path
from typing import Any

from tools import (
    ApprovalRequest,
    DECISION_ALLOW_ONCE,
    DECISION_ALLOW_SESSION,
    RISK_READ_ONLY,
    build_approval_request,
    execute_tool,
    get_tool_spec,
    resolve_workspace_root,
)

MAX_STEPS = 12
SYSTEM = (
    "你是运行在受控工作目录内的编程助手。"
    "可用工具包括：runtime_version、list_files、read_file、write_file、edit_file、shell。"
    "查询本机或工作目录信息时必须调用对应工具，不要猜测；"
    "查询运行时版本请调用 runtime_version，按工具返回的完整版本回答。"
    "如果用户拒绝了某次工具调用，请尊重用户决定，说明情况或给出替代方案，不要反复强行重试。"
)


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
# 类似 Java 的 Function<ApprovalRequest, ApprovalDecision>，返回 allow_once / allow_session / deny。
Approver = Callable[[ApprovalRequest], str]


class Agent:
    def __init__(
        self,
        protocol: str,
        complete: CompleteFn,
        workspace_root: str | Path = ".",
        approver: Approver | None = None,
    ) -> None:
        self.protocol = protocol
        self.complete = complete
        self.workspace_root = resolve_workspace_root(workspace_root)
        # fail-closed：未提供 approver 时，所有非 read_only 工具都会被自动拒绝。
        self.approver = approver
        self.history: list[dict[str, Any]] = []
        # 记录本会话用户选择“本会话自动允许”的工具名，reset() 时清空。
        self.session_approved_tools: set[str] = set()

    def reset(self) -> None:
        self.history.clear()
        self.session_approved_tools.clear()

    def _run_call(self, call: Call) -> tuple[str, bool]:
        spec = get_tool_spec(call.name)
        if spec is None:
            return f"未知工具：{call.name}", True
        if not isinstance(call.args, dict):
            return "工具参数必须是 JSON 对象", True
        if spec.risk != RISK_READ_ONLY and call.name not in self.session_approved_tools:
            if self.approver is None:
                return f"用户拒绝了本次工具调用（{call.name}）", True
            request = build_approval_request(spec, call.args)
            decision = self.approver(request)
            if decision == DECISION_ALLOW_SESSION:
                self.session_approved_tools.add(call.name)
            elif decision != DECISION_ALLOW_ONCE:
                return f"用户拒绝了本次工具调用（{call.name}）", True
        return execute_tool(call.name, call.args, self.workspace_root)

    def _tool_results(self, calls: list[Call]) -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        for call in calls:
            text, error = self._run_call(call)
            if self.protocol == "chat":
                items.append({"role": "tool", "tool_call_id": call.id, "content": text})
            elif self.protocol == "responses":
                items.append({"type": "function_call_output", "call_id": call.id, "output": text})
            else:
                items.append({"type": "tool_result", "tool_use_id": call.id, "content": text, "is_error": error})
        if self.protocol == "anthropic":
            return [{"role": "user", "content": items}]
        return items

    def send(self, question: str, on_text: TextCallback | None = None) -> str:
        if not question.strip():
            raise ValueError("问题不能为空")
        pending = self.history.copy()
        pending.append({"role": "user", "content": question})
        for step in range(MAX_STEPS):
            # complete 对应 Java 的 LlmClient.chat，on_text 对应 Consumer<String>。
            reply = self.complete(pending, on_text)
            pending.extend(reply.items)
            if not reply.calls:
                if not reply.text.strip():
                    raise ValueError("模型回复为空")
                self.history = pending  # 成功后才提交本轮历史
                return reply.text
            if step == MAX_STEPS - 1:
                break
            # extend 相当于 Java 的 addAll，下一次推理会看到这些工具结果。
            pending.extend(self._tool_results(reply.calls))
        raise RuntimeError(f"已达到 {MAX_STEPS} 次模型调用上限")
