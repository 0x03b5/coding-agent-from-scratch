"""Stage 4 会话持久化、上下文 Token 估算与按轮次边界压缩模块（零新增第三方依赖）。"""

from collections.abc import Callable
import copy
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import secrets
import tempfile
from typing import Any

SESSION_SCHEMA_VERSION = 1
DEFAULT_MAX_CONTEXT_TOKENS = 32000
DEFAULT_COMPACT_TRIGGER_RATIO = 0.75
DEFAULT_KEEP_RECENT_TURNS = 2

SUMMARY_PREFIX = "[历史对话压缩摘要]"
SUMMARY_ACK = "已了解上述历史摘要，请继续。"

_ITEM_TOKEN_OVERHEAD = 6
_MAX_SNIPPET_CHARS = 160
_MAX_FALLBACK_SUMMARY_CHARS = 2000
_SESSION_ID_PATTERN = re.compile(r"^[a-zA-Z0-9._-]{1,64}$")


def utc_now_iso() -> str:
    """生成带 Z 后缀的 UTC ISO-8601 时间戳。"""
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def validate_session_id(session_id: str) -> str:
    """严格校验 session_id，防御路径穿越（禁止 /、\\、..、空串及超长字符串）。"""
    if (
        not isinstance(session_id, str)
        or not _SESSION_ID_PATTERN.fullmatch(session_id)
        or ".." in session_id
        or session_id == "."
    ):
        raise ValueError(
            f"无效的 session_id：{session_id!r}（仅允许 1-64 位字母、数字、点、下划线和连字符，且不能包含 ..）"
        )
    return session_id


def generate_session_id() -> str:
    """生成人类可读的默认会话 ID，例如 20261227-172000-a1b2。"""
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    return f"{stamp}-{secrets.token_hex(2)}"


def _normalize_usage_dict(raw: dict[str, Any] | None) -> dict[str, int]:
    data = raw if isinstance(raw, dict) else {}
    return {
        "requests": int(data.get("requests", 0)),
        "input_tokens": int(data.get("input_tokens", 0)),
        "output_tokens": int(data.get("output_tokens", 0)),
        "total_tokens": int(data.get("total_tokens", 0)),
        "total_latency_ms": int(data.get("total_latency_ms", 0)),
    }


class SessionRecord:
    """持久化到磁盘的完整会话快照（显式 __init__ 便于对照 Java POJO）。"""

    def __init__(
        self,
        session_id: str,
        protocol: str,
        model: str,
        created_at: str,
        updated_at: str,
        history: list[dict[str, Any]],
        usage: dict[str, int] | None = None,
        compactions: int = 0,
        version: int = SESSION_SCHEMA_VERSION,
    ) -> None:
        self.version = version
        self.session_id = validate_session_id(session_id)
        self.protocol = protocol
        self.model = model
        self.created_at = created_at
        self.updated_at = updated_at
        self.history = copy.deepcopy(history)
        self.usage = _normalize_usage_dict(usage)
        self.compactions = int(compactions)

    def to_dict(self) -> dict[str, Any]:
        return {
            "version": self.version,
            "session_id": self.session_id,
            "protocol": self.protocol,
            "model": self.model,
            "created_at": self.created_at,
            "updated_at": self.updated_at,
            "history": copy.deepcopy(self.history),
            "usage": dict(self.usage),
            "compactions": self.compactions,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "SessionRecord":
        if not isinstance(data, dict):
            raise ValueError("会话 JSON 顶层必须是对象")
        version = int(data.get("version", 0))
        if version != SESSION_SCHEMA_VERSION:
            raise ValueError(f"不支持的会话文件版本：{version}")
        history = data.get("history")
        if not isinstance(history, list):
            raise ValueError("会话 history 字段必须是数组")
        return cls(
            version=version,
            session_id=str(data.get("session_id", "")),
            protocol=str(data.get("protocol", "")),
            model=str(data.get("model", "")),
            created_at=str(data.get("created_at", "")),
            updated_at=str(data.get("updated_at", "")),
            history=history,
            usage=_normalize_usage_dict(data.get("usage")),
            compactions=int(data.get("compactions", 0)),
        )

    def __repr__(self) -> str:
        return (
            f"SessionRecord(version={self.version}, session_id={self.session_id!r}, "
            f"protocol={self.protocol!r}, model={self.model!r}, "
            f"messages={len(self.history)}, compactions={self.compactions})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, SessionRecord):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class SessionSummary:
    """用于 /sessions 列表展示的轻量会话摘要。"""

    def __init__(
        self,
        session_id: str,
        protocol: str,
        model: str,
        created_at: str,
        updated_at: str,
        message_count: int,
        estimated_tokens: int,
        compactions: int,
        path: str,
    ) -> None:
        self.session_id = session_id
        self.protocol = protocol
        self.model = model
        self.created_at = created_at
        self.updated_at = updated_at
        self.message_count = message_count
        self.estimated_tokens = estimated_tokens
        self.compactions = compactions
        self.path = path

    def to_dict(self) -> dict[str, Any]:
        return {
            "session_id": self.session_id,
            "protocol": self.protocol,
            "model": self.model,
            "created_at": self.created_at,
            "updated_at": self.updated_at,
            "message_count": self.message_count,
            "estimated_tokens": self.estimated_tokens,
            "compactions": self.compactions,
            "path": self.path,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "SessionSummary":
        return cls(
            session_id=str(data["session_id"]),
            protocol=str(data["protocol"]),
            model=str(data.get("model", "")),
            created_at=str(data.get("created_at", "")),
            updated_at=str(data.get("updated_at", "")),
            message_count=int(data.get("message_count", 0)),
            estimated_tokens=int(data.get("estimated_tokens", 0)),
            compactions=int(data.get("compactions", 0)),
            path=str(data.get("path", "")),
        )

    def __repr__(self) -> str:
        return (
            f"SessionSummary(session_id={self.session_id!r}, protocol={self.protocol!r}, "
            f"model={self.model!r}, message_count={self.message_count}, "
            f"estimated_tokens={self.estimated_tokens}, compactions={self.compactions})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, SessionSummary):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class CompactionResult:
    """一次上下文压缩操作的执行结果统计。"""

    def __init__(
        self,
        compacted: bool,
        before_messages: int,
        after_messages: int,
        before_tokens: int,
        after_tokens: int,
        summarized_turns: int,
        kept_turns: int,
        used_fallback: bool = False,
        summary: str = "",
    ) -> None:
        self.compacted = compacted
        self.before_messages = before_messages
        self.after_messages = after_messages
        self.before_tokens = before_tokens
        self.after_tokens = after_tokens
        self.summarized_turns = summarized_turns
        self.kept_turns = kept_turns
        self.used_fallback = used_fallback
        self.summary = summary

    def to_dict(self) -> dict[str, Any]:
        return {
            "compacted": self.compacted,
            "before_messages": self.before_messages,
            "after_messages": self.after_messages,
            "before_tokens": self.before_tokens,
            "after_tokens": self.after_tokens,
            "summarized_turns": self.summarized_turns,
            "kept_turns": self.kept_turns,
            "used_fallback": self.used_fallback,
            "summary": self.summary,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "CompactionResult":
        return cls(
            compacted=bool(data["compacted"]),
            before_messages=int(data["before_messages"]),
            after_messages=int(data["after_messages"]),
            before_tokens=int(data["before_tokens"]),
            after_tokens=int(data["after_tokens"]),
            summarized_turns=int(data["summarized_turns"]),
            kept_turns=int(data["kept_turns"]),
            used_fallback=bool(data.get("used_fallback", False)),
            summary=str(data.get("summary", "")),
        )

    def __repr__(self) -> str:
        return (
            f"CompactionResult(compacted={self.compacted}, "
            f"messages={self.before_messages}->{self.after_messages}, "
            f"tokens={self.before_tokens}->{self.after_tokens}, "
            f"summarized_turns={self.summarized_turns}, kept_turns={self.kept_turns}, "
            f"used_fallback={self.used_fallback})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, CompactionResult):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class ContextStats:
    """当前会话的上下文窗口占用与压缩统计。"""

    def __init__(
        self,
        messages: int,
        turns: int,
        estimated_tokens: int,
        max_context_tokens: int,
        usage_ratio: float,
        compactions: int,
    ) -> None:
        self.messages = messages
        self.turns = turns
        self.estimated_tokens = estimated_tokens
        self.max_context_tokens = max_context_tokens
        self.usage_ratio = usage_ratio
        self.compactions = compactions

    def to_dict(self) -> dict[str, Any]:
        return {
            "messages": self.messages,
            "turns": self.turns,
            "estimated_tokens": self.estimated_tokens,
            "max_context_tokens": self.max_context_tokens,
            "usage_ratio": self.usage_ratio,
            "compactions": self.compactions,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "ContextStats":
        return cls(
            messages=int(data["messages"]),
            turns=int(data["turns"]),
            estimated_tokens=int(data["estimated_tokens"]),
            max_context_tokens=int(data["max_context_tokens"]),
            usage_ratio=float(data["usage_ratio"]),
            compactions=int(data["compactions"]),
        )

    def format_summary(self) -> str:
        percent = self.usage_ratio * 100.0
        return (
            f"上下文 ~{self.estimated_tokens} / {self.max_context_tokens} ({percent:.1f}%) | "
            f"消息 {self.messages} 条 ({self.turns} 轮) | 压缩 {self.compactions} 次"
        )

    def __repr__(self) -> str:
        return (
            f"ContextStats(messages={self.messages}, turns={self.turns}, "
            f"estimated_tokens={self.estimated_tokens}, max_context_tokens={self.max_context_tokens}, "
            f"usage_ratio={self.usage_ratio:.4f}, compactions={self.compactions})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, ContextStats):
            return NotImplemented
        return self.to_dict() == other.to_dict()


class SessionStore:
    """基于本地目录的 JSON 会话存储（类似 Java 的 FileSessionRepository，写入采用临时文件原子替换）。"""

    def __init__(self, session_dir: str | Path) -> None:
        self.session_dir = Path(session_dir).resolve()

    def session_path(self, session_id: str) -> Path:
        valid_id = validate_session_id(session_id)
        candidate = (self.session_dir / f"{valid_id}.json").resolve()
        if candidate.parent != self.session_dir:
            raise ValueError(f"会话路径越界：{session_id!r}")
        return candidate

    def save(self, record: SessionRecord) -> Path:
        target = self.session_path(record.session_id)
        self.session_dir.mkdir(parents=True, exist_ok=True)
        payload = json.dumps(record.to_dict(), ensure_ascii=False, indent=2) + "\n"
        tmp_path: Path | None = None
        try:
            with tempfile.NamedTemporaryFile(
                mode="w",
                encoding="utf-8",
                dir=self.session_dir,
                prefix=f".{record.session_id}.",
                suffix=".tmp",
                delete=False,
            ) as handle:
                tmp_path = Path(handle.name)
                handle.write(payload)
                handle.flush()
                os.fsync(handle.fileno())
            os.replace(tmp_path, target)
            tmp_path = None
        finally:
            if tmp_path is not None and tmp_path.exists():
                try:
                    tmp_path.unlink()
                except OSError:
                    pass
        return target

    def load(self, session_id: str) -> SessionRecord:
        path = self.session_path(session_id)
        if not path.exists() or not path.is_file():
            raise FileNotFoundError(f"会话不存在：{session_id}")
        raw_text = path.read_text(encoding="utf-8")
        data = json.loads(raw_text)
        return SessionRecord.from_dict(data)

    def list_sessions(self) -> list[SessionSummary]:
        if not self.session_dir.exists() or not self.session_dir.is_dir():
            return []
        entries: list[tuple[str, int, str, SessionSummary]] = []
        for item in self.session_dir.iterdir():
            if not item.is_file() or item.name.startswith(".") or item.suffix != ".json":
                continue
            try:
                record = SessionRecord.from_dict(json.loads(item.read_text(encoding="utf-8")))
                mtime_ns = item.stat().st_mtime_ns
            except (OSError, ValueError, json.JSONDecodeError):
                continue
            summary = SessionSummary(
                session_id=record.session_id,
                protocol=record.protocol,
                model=record.model,
                created_at=record.created_at,
                updated_at=record.updated_at,
                message_count=len(record.history),
                estimated_tokens=estimate_tokens(record.history),
                compactions=record.compactions,
                path=str(item),
            )
            entries.append((record.updated_at, mtime_ns, record.session_id, summary))
        entries.sort(key=lambda row: (row[0], row[1], row[2]), reverse=True)
        return [row[3] for row in entries]

    def find_latest(self) -> SessionRecord | None:
        summaries = self.list_sessions()
        if not summaries:
            return None
        return self.load(summaries[0].session_id)


def estimate_tokens(history: list[dict[str, Any]]) -> int:
    """确定性、零依赖的 Token 估算器：每条消息固定结构开销 + UTF-8 字节启发式（兼容中英文与三协议结构）。"""
    total = 0
    for item in history:
        serialized = json.dumps(item, ensure_ascii=False, separators=(",", ":"))
        byte_len = len(serialized.encode("utf-8"))
        total += _ITEM_TOKEN_OVERHEAD + max(1, (byte_len + 3) // 4)
    return total


def is_real_user_message(item: dict[str, Any]) -> bool:
    """判断是否为真实用户文本提问（排除 Anthropic 的 tool_result 列表与 Responses 的 function_call_output）。"""
    return item.get("role") == "user" and isinstance(item.get("content"), str)


def group_history_turns(history: list[dict[str, Any]]) -> list[list[dict[str, Any]]]:
    """按真实用户消息边界将历史切分为原子轮次，绝不拆散任何 tool_call 与其对应的 tool_result。"""
    turns: list[list[dict[str, Any]]] = []
    current: list[dict[str, Any]] = []
    for item in history:
        if is_real_user_message(item) and current:
            turns.append(current)
            current = [item]
        else:
            current.append(item)
    if current:
        turns.append(current)
    return turns


def _truncate_text(text: str, limit: int = _MAX_SNIPPET_CHARS) -> str:
    cleaned = " ".join(text.strip().split())
    if len(cleaned) <= limit:
        return cleaned
    return cleaned[: limit - 3] + "..."


def _extract_item_lines(item: dict[str, Any]) -> list[str]:
    lines: list[str] = []
    role = item.get("role")
    item_type = item.get("type")
    content = item.get("content")

    if role == "user" and isinstance(content, str):
        text = content.strip()
        if text.startswith(SUMMARY_PREFIX):
            body = text[len(SUMMARY_PREFIX) :].strip()
            if body:
                lines.append(f"既有摘要：{_truncate_text(body, 320)}")
        elif text:
            lines.append(f"用户：{_truncate_text(text)}")
        return lines

    if role == "user" and isinstance(content, list):
        for block in content:
            if isinstance(block, dict) and block.get("type") == "tool_result":
                result_text = str(block.get("content", ""))
                prefix = "工具错误" if block.get("is_error") else "工具结果"
                lines.append(f"{prefix}：{_truncate_text(result_text)}")
        return lines

    if role == "assistant":
        if isinstance(content, str) and content.strip():
            lines.append(f"助手：{_truncate_text(content)}")
        elif isinstance(content, list):
            for block in content:
                if not isinstance(block, dict):
                    continue
                btype = block.get("type")
                if btype == "text" and block.get("text"):
                    lines.append(f"助手：{_truncate_text(str(block['text']))}")
                elif btype == "tool_use":
                    name = block.get("name", "unknown")
                    args_str = json.dumps(block.get("input", {}), ensure_ascii=False)
                    lines.append(f"调用工具 {name}({_truncate_text(args_str, 100)})")
        for tc in item.get("tool_calls") or []:
            if isinstance(tc, dict):
                fn = tc.get("function") or {}
                name = fn.get("name", "unknown")
                args_str = str(fn.get("arguments", "{}"))
                lines.append(f"调用工具 {name}({_truncate_text(args_str, 100)})")
        return lines

    if role == "tool":
        lines.append(f"工具结果：{_truncate_text(str(content or ''))}")
        return lines

    if item_type == "function_call":
        name = item.get("name", "unknown")
        args_str = str(item.get("arguments", "{}"))
        lines.append(f"调用工具 {name}({_truncate_text(args_str, 100)})")
        return lines

    if item_type == "function_call_output":
        lines.append(f"工具结果：{_truncate_text(str(item.get('output', '')))}")
        return lines

    if item_type == "message":
        for part in item.get("content") or []:
            if isinstance(part, dict):
                text = part.get("text") or part.get("refusal") or ""
                if text:
                    lines.append(f"助手：{_truncate_text(str(text))}")
        return lines

    return lines


def _render_turns_transcript(turns: list[list[dict[str, Any]]]) -> str:
    blocks: list[str] = []
    for index, turn in enumerate(turns, start=1):
        turn_lines: list[str] = []
        for item in turn:
            turn_lines.extend(_extract_item_lines(item))
        if turn_lines:
            blocks.append(f"第 {index} 轮：\n" + "\n".join(f"- {line}" for line in turn_lines))
    return "\n\n".join(blocks)


def _build_deterministic_fallback_summary(turns: list[list[dict[str, Any]]]) -> str:
    """确定性抽取式回退摘要：当模型摘要失败、返回空白或意外调用工具时兜底，绝不崩溃。"""
    transcript = _render_turns_transcript(turns)
    if not transcript:
        return "（历史轮次无可读文本内容）"
    header = f"共压缩 {len(turns)} 轮较早对话（自动回退摘要）：\n"
    budget = _MAX_FALLBACK_SUMMARY_CHARS - len(header)
    if len(transcript) <= budget:
        return header + transcript
    return header + transcript[: max(0, budget - 18)] + "\n...（其余较早内容已省略）"


def compact_history(
    history: list[dict[str, Any]],
    complete_fn: Callable[[list[dict[str, Any]], Any], Any] | None,
    keep_recent_turns: int = DEFAULT_KEEP_RECENT_TURNS,
) -> tuple[list[dict[str, Any]], CompactionResult]:
    """压缩较早轮次并完整保留最近 keep_recent_turns 轮（支持两级摘要与三协议兼容交替摘要对）。"""
    if keep_recent_turns < 1:
        raise ValueError("keep_recent_turns 必须大于等于 1")

    before_messages = len(history)
    before_tokens = estimate_tokens(history)
    turns = group_history_turns(history)
    if len(turns) <= keep_recent_turns:
        result = CompactionResult(
            compacted=False,
            before_messages=before_messages,
            after_messages=before_messages,
            before_tokens=before_tokens,
            after_tokens=before_tokens,
            summarized_turns=0,
            kept_turns=len(turns),
            used_fallback=False,
            summary="",
        )
        return copy.deepcopy(history), result

    older_turns = turns[:-keep_recent_turns]
    recent_turns = turns[-keep_recent_turns:]
    transcript = _render_turns_transcript(older_turns)

    summary_text = ""
    used_fallback = False
    if complete_fn is not None and transcript:
        prompt = (
            "请将以下较早的对话历史压缩为简洁的中文摘要，保留关键目标、重要决策、"
            "已修改的文件、关键工具结果以及未完成事项。只输出摘要正文，不要调用任何工具。\n\n"
            f"{transcript}"
        )
        try:
            reply = complete_fn([{"role": "user", "content": prompt}], None)
            reply_calls = getattr(reply, "calls", None) or []
            reply_text = str(getattr(reply, "text", "") or "").strip()
            if not reply_calls and reply_text:
                summary_text = reply_text
            else:
                used_fallback = True
        except Exception:  # noqa: BLE001
            used_fallback = True
    else:
        used_fallback = True

    if not summary_text:
        summary_text = _build_deterministic_fallback_summary(older_turns)
        used_fallback = True

    summary_pair: list[dict[str, Any]] = [
        {"role": "user", "content": f"{SUMMARY_PREFIX}\n{summary_text}"},
        {"role": "assistant", "content": SUMMARY_ACK},
    ]
    kept_items = [copy.deepcopy(item) for turn in recent_turns for item in turn]
    new_history = summary_pair + kept_items
    after_tokens = estimate_tokens(new_history)

    result = CompactionResult(
        compacted=True,
        before_messages=before_messages,
        after_messages=len(new_history),
        before_tokens=before_tokens,
        after_tokens=after_tokens,
        summarized_turns=len(older_turns),
        kept_turns=len(recent_turns),
        used_fallback=used_fallback,
        summary=summary_text,
    )
    return new_history, result
