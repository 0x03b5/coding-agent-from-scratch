"""Stage 5 生命周期事件总线：强类型 AgentEvent、同步发布订阅、环形缓冲与订阅者异常隔离。"""

from collections import deque
from collections.abc import Callable
import copy
import threading
from typing import Any

from session import utc_now_iso

# 统一生命周期事件类型（与 Java / Go / TypeScript 模块对齐）。
EVENT_TURN_START = "turn_start"
EVENT_LLM_REQUEST = "llm_request"
EVENT_LLM_RESPONSE = "llm_response"
EVENT_TOOL_BEFORE = "tool_before"
EVENT_TOOL_AFTER = "tool_after"
EVENT_COMPACTION = "compaction"
EVENT_TURN_END = "turn_end"
EVENT_SUBAGENT_START = "subagent_start"
EVENT_SUBAGENT_END = "subagent_end"

ALL_EVENT_TYPES = (
    EVENT_TURN_START,
    EVENT_LLM_REQUEST,
    EVENT_LLM_RESPONSE,
    EVENT_TOOL_BEFORE,
    EVENT_TOOL_AFTER,
    EVENT_COMPACTION,
    EVENT_TURN_END,
    EVENT_SUBAGENT_START,
    EVENT_SUBAGENT_END,
)

DEFAULT_EVENT_BUFFER_SIZE = 50


class AgentEvent:
    """一次 Agent 生命周期事件快照，显式写出 __init__/__repr__/__eq__ 便于对照 Java POJO。"""

    def __init__(
        self,
        event_type: str,
        timestamp: str,
        session_id: str,
        step: int = 0,
        data: dict[str, Any] | None = None,
    ) -> None:
        self.event_type = event_type
        self.timestamp = timestamp
        self.session_id = session_id
        self.step = step
        self.data: dict[str, Any] = copy.deepcopy(data) if data is not None else {}

    def to_dict(self) -> dict[str, Any]:
        return {
            "event_type": self.event_type,
            "timestamp": self.timestamp,
            "session_id": self.session_id,
            "step": self.step,
            "data": copy.deepcopy(self.data),
        }

    def __repr__(self) -> str:
        return (
            f"AgentEvent(event_type={self.event_type!r}, timestamp={self.timestamp!r}, "
            f"session_id={self.session_id!r}, step={self.step}, data={self.data!r})"
        )

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, AgentEvent):
            return NotImplemented
        return self.to_dict() == other.to_dict()


# 类似 Java 的 Consumer<AgentEvent> 与取消订阅回调 Runnable。
EventListener = Callable[[AgentEvent], None]
Unsubscribe = Callable[[], None]


class EventBus:
    """线程安全的同步内存事件总线（类似 Java synchronized / ReentrantLock 保护的发布订阅器）。"""

    def __init__(self, max_buffer_size: int = DEFAULT_EVENT_BUFFER_SIZE) -> None:
        if max_buffer_size < 1:
            raise ValueError("max_buffer_size 必须大于等于 1")
        self.max_buffer_size = max_buffer_size
        # Stage 6 支持并发 SubAgent 共享同一 EventBus，使用互斥锁保护缓冲与订阅表。
        self._lock = threading.Lock()
        # deque(maxlen=N) 天然实现固定容量环形缓冲区，超出时自动淘汰最旧事件。
        self._buffer: deque[AgentEvent] = deque(maxlen=max_buffer_size)
        self._subscribers: list[tuple[int, EventListener]] = []
        self._next_token = 1

    def subscribe(self, listener: EventListener) -> Unsubscribe:
        """注册订阅者并返回幂等的取消订阅函数。"""
        with self._lock:
            token = self._next_token
            self._next_token += 1
            self._subscribers.append((token, listener))

        def unsubscribe() -> None:
            with self._lock:
                self._subscribers = [(item_id, fn) for item_id, fn in self._subscribers if item_id != token]

        return unsubscribe

    def publish(self, event: AgentEvent) -> None:
        """同步分发事件：先在锁内写入环形缓冲并拍订阅者快照，再在锁外依次通知避免死锁。"""
        with self._lock:
            self._buffer.append(event)
            # 对订阅者列表拍快照，避免回调内部动态 subscribe / unsubscribe 引发遍历异常或锁重入。
            snapshot = list(self._subscribers)
        for _token, listener in snapshot:
            try:
                listener(event)
            except Exception:  # noqa: BLE001
                # 错误隔离：某个日志/追踪插件抛错绝不能中断主 Agent.send() 循环。
                continue

    def emit(
        self,
        event_type: str,
        session_id: str = "",
        step: int = 0,
        data: dict[str, Any] | None = None,
    ) -> AgentEvent:
        """便捷构造当前 UTC 时间戳的 AgentEvent 并立即发布。"""
        event = AgentEvent(
            event_type=event_type,
            timestamp=utc_now_iso(),
            session_id=session_id,
            step=step,
            data=data,
        )
        self.publish(event)
        return event

    def recent_events(self, limit: int = 20) -> list[AgentEvent]:
        """按时间正序返回最近最多 limit 条事件（默认 20 条，上限受环形缓冲容量约束）。"""
        if limit <= 0:
            return []
        with self._lock:
            events = list(self._buffer)
        return events[-limit:]

    def clear_events(self) -> None:
        with self._lock:
            self._buffer.clear()

    def subscriber_count(self) -> int:
        with self._lock:
            return len(self._subscribers)

    def __repr__(self) -> str:
        with self._lock:
            buffered = len(self._buffer)
            subscribers = len(self._subscribers)
        return (
            f"EventBus(max_buffer_size={self.max_buffer_size}, "
            f"buffered={buffered}, subscribers={subscribers})"
        )


def format_event_line(event: AgentEvent) -> str:
    """将 AgentEvent 格式化为适合 /events 与 --trace-events 展示的单行摘要。"""
    parts: list[str] = [f"step={event.step}", event.event_type]
    data = event.data
    if event.event_type == EVENT_TURN_START:
        if "question_length" in data:
            parts.append(f"q_len={data['question_length']}")
        if "history_messages" in data:
            parts.append(f"history={data['history_messages']}")
    elif event.event_type == EVENT_LLM_REQUEST:
        if data.get("protocol"):
            parts.append(f"protocol={data['protocol']}")
        if "message_count" in data:
            parts.append(f"messages={data['message_count']}")
    elif event.event_type == EVENT_LLM_RESPONSE:
        parts.append(f"calls={data.get('tool_calls', 0)}")
        parts.append(f"tokens={data.get('total_tokens', 0)}")
        parts.append(f"duration_ms={data.get('duration_ms', 0)}")
    elif event.event_type == EVENT_TOOL_BEFORE:
        parts.append(f"tool={data.get('tool_name', '')}")
        parts.append(f"risk={data.get('risk', '')}")
    elif event.event_type == EVENT_TOOL_AFTER:
        parts.append(f"tool={data.get('tool_name', '')}")
        if data.get("decision"):
            parts.append(f"decision={data['decision']}")
        parts.append(f"error={data.get('error', False)}")
        parts.append(f"duration_ms={data.get('duration_ms', 0)}")
    elif event.event_type == EVENT_COMPACTION:
        if data.get("trigger"):
            parts.append(f"trigger={data['trigger']}")
        parts.append(f"messages={data.get('before_messages', 0)}->{data.get('after_messages', 0)}")
        parts.append(f"tokens={data.get('before_tokens', 0)}->{data.get('after_tokens', 0)}")
    elif event.event_type == EVENT_TURN_END:
        parts.append(f"success={data.get('success', True)}")
        if data.get("error"):
            parts.append(f"error={data['error']}")
    elif event.event_type == EVENT_SUBAGENT_START:
        if data.get("task_id"):
            parts.append(f"task={data['task_id']}")
        if data.get("role"):
            parts.append(f"role={data['role']}")
        parts.append(f"allow_write={data.get('allow_write', False)}")
    elif event.event_type == EVENT_SUBAGENT_END:
        if data.get("task_id"):
            parts.append(f"task={data['task_id']}")
        if data.get("role"):
            parts.append(f"role={data['role']}")
        parts.append(f"success={data.get('success', True)}")
        parts.append(f"tokens={data.get('total_tokens', 0)}")
        parts.append(f"duration_ms={data.get('duration_ms', 0)}")
        if data.get("error"):
            parts.append(f"error={data['error']}")
    elif data:
        parts.append(str(data))
    return " ".join(parts)
