package main

import (
	"fmt"
	"os"
	"slices"
	"sync"
	"time"
)

const defaultEventBufferSize = 50

// EventType 表示 Agent 生命周期事件的类型，类似 Java 的枚举（enum）。
type EventType string

const (
	EventTurnStart     EventType = "turn_start"
	EventLLMRequest    EventType = "llm_request"
	EventLLMResponse   EventType = "llm_response"
	EventToolBefore    EventType = "tool_before"
	EventToolAfter     EventType = "tool_after"
	EventCompaction    EventType = "compaction"
	EventTurnEnd       EventType = "turn_end"
	EventSubAgentStart EventType = "subagent_start"
	EventSubAgentEnd   EventType = "subagent_end"
)

// AgentEvent 是事件总线中流转的强类型生命周期事件（对应 Java 的不可变 Event record）。
type AgentEvent struct {
	Type      EventType      `json:"type"`
	Timestamp string         `json:"timestamp"`
	SessionID string         `json:"session_id"`
	Step      int            `json:"step"`
	Data      map[string]any `json:"data,omitempty"`
}

type eventSubscriber struct {
	id int
	fn func(AgentEvent)
}

// EventBus 是同步发布/订阅的事件总线，内置最近 50 条事件的环形缓存，并对订阅者 panic 做安全隔离。
// 对应 Java 中的监听器列表 + CopyOnWrite 快照遍历 + try/catch 异常隔离。
type EventBus struct {
	mu          sync.Mutex
	capacity    int
	buffer      []AgentEvent
	nextSubID   int
	subscribers []eventSubscriber
}

// NewEventBus 创建一个默认缓存 50 条历史事件的事件总线。
func NewEventBus() *EventBus {
	return &EventBus{
		capacity: defaultEventBufferSize,
	}
}

// Subscribe 注册一个事件订阅函数，并返回用于取消订阅的回调函数（多次调用安全）。
func (b *EventBus) Subscribe(fn func(AgentEvent)) func() {
	if b == nil || fn == nil {
		return func() {}
	}
	b.mu.Lock()
	b.nextSubID++
	id := b.nextSubID
	b.subscribers = append(b.subscribers, eventSubscriber{id: id, fn: fn})
	b.mu.Unlock()

	return func() {
		b.mu.Lock()
		defer b.mu.Unlock()
		for i, sub := range b.subscribers {
			if sub.id == id {
				b.subscribers = append(b.subscribers[:i], b.subscribers[i+1:]...)
				return
			}
		}
	}
}

// Publish 同步发布一条事件：先写入最近事件缓存，再按订阅顺序逐个通知订阅者。
// 任意订阅者发生 panic 都会被安全捕获，绝不会影响其他订阅者或主 Agent.Send 流程。
func (b *EventBus) Publish(event AgentEvent) {
	if b == nil {
		return
	}
	if event.Timestamp == "" {
		event.Timestamp = time.Now().UTC().Format(time.RFC3339Nano)
	}

	b.mu.Lock()
	capSize := b.capacity
	if capSize <= 0 {
		capSize = defaultEventBufferSize
	}
	b.buffer = append(b.buffer, event)
	if len(b.buffer) > capSize {
		// 仅保留最新的 capSize 条事件，并复制切片以释放旧底层数组。
		b.buffer = slices.Clone(b.buffer[len(b.buffer)-capSize:])
	}
	// 复制当前订阅者快照后再释放锁，避免订阅者在回调中 Subscribe/Unsubscribe 引发死锁。
	subs := slices.Clone(b.subscribers)
	b.mu.Unlock()

	for _, sub := range subs {
		safeInvokeSubscriber(sub.fn, event)
	}
}

// RecentEvents 返回最近最多 limit 条事件（按时间从旧到新排列）；limit <= 0 时返回全部缓存事件。
func (b *EventBus) RecentEvents(limit int) []AgentEvent {
	if b == nil {
		return nil
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if len(b.buffer) == 0 {
		return nil
	}
	if limit <= 0 || limit >= len(b.buffer) {
		return slices.Clone(b.buffer)
	}
	return slices.Clone(b.buffer[len(b.buffer)-limit:])
}

// safeInvokeSubscriber 用 defer + recover 隔离订阅者 panic，类似 Java 中的 try { listener.accept(ev); } catch (Throwable t) {}。
func safeInvokeSubscriber(fn func(AgentEvent), event AgentEvent) {
	defer func() {
		if r := recover(); r != nil {
			_, _ = fmt.Fprintf(os.Stderr, "[event-bus] 订阅者处理事件 %s 时发生 panic（已隔离恢复）: %v\n", event.Type, r)
		}
	}()
	fn(event)
}

// formatEventLine 将 AgentEvent 格式化为简洁可读的单行日志，供 ConsoleTracerPlugin 和 /events 共用。
func formatEventLine(ev AgentEvent) string {
	ts := ev.Timestamp
	if parsed, err := time.Parse(time.RFC3339Nano, ev.Timestamp); err == nil {
		ts = parsed.Local().Format("15:04:05")
	}
	detail := formatEventDetail(ev)
	if detail != "" {
		return fmt.Sprintf("[event] %s %-12s step=%d %s", ts, ev.Type, ev.Step, detail)
	}
	return fmt.Sprintf("[event] %s %-12s step=%d", ts, ev.Type, ev.Step)
}

func formatEventDetail(ev AgentEvent) string {
	if len(ev.Data) == 0 {
		return ""
	}
	switch ev.Type {
	case EventTurnStart:
		if q := str(ev.Data["question"]); q != "" {
			return fmt.Sprintf("question=%q", truncateRunes(q, 60))
		}
	case EventLLMRequest:
		return fmt.Sprintf("protocol=%s model=%s messages=%v", str(ev.Data["protocol"]), str(ev.Data["model"]), ev.Data["message_count"])
	case EventLLMResponse:
		if errMsg := str(ev.Data["error"]); errMsg != "" {
			return fmt.Sprintf("error=%q", truncateRunes(errMsg, 80))
		}
		return fmt.Sprintf("calls=%v tokens=%v duration=%vms", ev.Data["tool_calls"], ev.Data["total_tokens"], ev.Data["duration_ms"])
	case EventToolBefore:
		return fmt.Sprintf("tool=%s risk=%s", str(ev.Data["tool_name"]), str(ev.Data["risk"]))
	case EventToolAfter:
		return fmt.Sprintf("tool=%s decision=%s err=%v duration=%vms", str(ev.Data["tool_name"]), str(ev.Data["decision"]), ev.Data["error"], ev.Data["duration_ms"])
	case EventCompaction:
		return fmt.Sprintf("messages=%v->%v tokens=%v->%v auto=%v", ev.Data["before_messages"], ev.Data["after_messages"], ev.Data["before_tokens"], ev.Data["after_tokens"], ev.Data["auto"])
	case EventTurnEnd:
		if errMsg := str(ev.Data["error"]); errMsg != "" {
			return fmt.Sprintf("success=false error=%q duration=%vms", truncateRunes(errMsg, 80), ev.Data["duration_ms"])
		}
		return fmt.Sprintf("success=%v duration=%vms", ev.Data["success"], ev.Data["duration_ms"])
	case EventSubAgentStart:
		return fmt.Sprintf("id=%s role=%s allow_write=%v max_steps=%v task=%q",
			str(ev.Data["task_id"]), str(ev.Data["role"]), ev.Data["allow_write"], ev.Data["max_steps"], truncateRunes(str(ev.Data["task"]), 60))
	case EventSubAgentEnd:
		if errMsg := str(ev.Data["error"]); errMsg != "" {
			return fmt.Sprintf("id=%s role=%s success=false error=%q tokens=%v duration=%vms",
				str(ev.Data["task_id"]), str(ev.Data["role"]), truncateRunes(errMsg, 80), ev.Data["total_tokens"], ev.Data["duration_ms"])
		}
		return fmt.Sprintf("id=%s role=%s success=%v tokens=%v duration=%vms",
			str(ev.Data["task_id"]), str(ev.Data["role"]), ev.Data["success"], ev.Data["total_tokens"], ev.Data["duration_ms"])
	}
	return ""
}
