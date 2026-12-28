// 生命周期事件总线（相当于 Java 中的轻量级同步 EventBus / ApplicationEventPublisher）。
// 使用固定容量的环形缓冲区保留最近事件，并在分发时隔离监听者异常，确保插件故障永不拖垮主循环。

export type AgentEventType =
  | 'turn_start'
  | 'llm_request'
  | 'llm_response'
  | 'tool_before'
  | 'tool_after'
  | 'compaction'
  | 'subagent_start'
  | 'subagent_end'
  | 'turn_end';

export type AgentEvent = {
  type: AgentEventType;
  timestamp: string;
  sessionId: string;
  step: number;
  data: Record<string, unknown>;
};

// 相当于 Java 的 Consumer<AgentEvent>。
export type EventListener = (event: AgentEvent) => void;

export const DEFAULT_MAX_EVENTS = 50;

export class EventBus {
  private readonly maxEvents: number;
  private readonly listeners = new Set<EventListener>();
  private readonly buffer: AgentEvent[] = [];

  constructor(maxEvents = DEFAULT_MAX_EVENTS) {
    if (!Number.isInteger(maxEvents) || maxEvents <= 0) {
      throw new Error('maxEvents 必须是大于 0 的整数');
    }
    this.maxEvents = maxEvents;
  }

  /**
   * 订阅所有生命周期事件，返回取消订阅函数（unsubscribe）。
   */
  subscribe(listener: EventListener): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  /**
   * 同步发布事件：先写入环形缓冲区，再依次通知订阅者。
   * 单个订阅者抛出异常会被隔离，不影响后续订阅者与 Agent 主流程。
   */
  emit(event: AgentEvent): void {
    this.buffer.push(event);
    if (this.buffer.length > this.maxEvents) {
      this.buffer.shift();
    }

    // 遍历快照，避免监听者在回调中取消订阅导致迭代顺序变化。
    const snapshot = [...this.listeners];
    for (const listener of snapshot) {
      try {
        listener(event);
      } catch {
        // 错误隔离：忽略有缺陷的订阅者异常，保护 Agent.send 不崩溃。
      }
    }
  }

  /**
   * 便捷方法：自动填充当前时间戳并发布事件。
   */
  publish(
    type: AgentEventType,
    sessionId: string,
    step: number,
    data: Record<string, unknown> = {},
  ): AgentEvent {
    const event: AgentEvent = {
      type,
      timestamp: new Date().toISOString(),
      sessionId,
      step,
      data,
    };
    this.emit(event);
    return event;
  }

  /**
   * 返回最近的事件快照；传入 limit 时只取最后 limit 条。
   */
  recentEvents(limit?: number): AgentEvent[] {
    if (limit === undefined) {
      return [...this.buffer];
    }
    if (!Number.isInteger(limit) || limit <= 0) {
      return [];
    }
    if (limit >= this.buffer.length) {
      return [...this.buffer];
    }
    return this.buffer.slice(this.buffer.length - limit);
  }

  clear(): void {
    this.buffer.length = 0;
  }
}

/**
 * 将生命周期事件格式化为简洁可读的单行日志，供 console-tracer 与 /events 复用。
 */
export function formatAgentEvent(event: AgentEvent): string {
  const details: string[] = [];
  const data = event.data;

  switch (event.type) {
    case 'turn_start':
      if (typeof data.question === 'string') {
        const preview = data.question.replace(/\s+/g, ' ').slice(0, 48);
        details.push(`question="${preview}"`);
      }
      break;
    case 'llm_request':
      if (typeof data.model === 'string') {
        details.push(`model=${data.model}`);
      }
      if (typeof data.messageCount === 'number') {
        details.push(`messages=${data.messageCount}`);
      }
      break;
    case 'llm_response':
      if (typeof data.toolCalls === 'number') {
        details.push(`calls=${data.toolCalls}`);
      }
      if (typeof data.durationMs === 'number') {
        details.push(`duration=${data.durationMs}ms`);
      }
      break;
    case 'tool_before':
      if (typeof data.toolName === 'string') {
        details.push(`tool=${data.toolName}`);
      }
      if (typeof data.risk === 'string') {
        details.push(`risk=${data.risk}`);
      }
      break;
    case 'tool_after':
      if (typeof data.toolName === 'string') {
        details.push(`tool=${data.toolName}`);
      }
      if (typeof data.decision === 'string') {
        details.push(`decision=${data.decision}`);
      }
      if (typeof data.error === 'boolean') {
        details.push(`error=${String(data.error)}`);
      }
      if (typeof data.durationMs === 'number') {
        details.push(`duration=${data.durationMs}ms`);
      }
      if (typeof data.reason === 'string' && data.reason.length > 0) {
        details.push(`reason="${data.reason}"`);
      }
      break;
    case 'compaction':
      if (typeof data.mode === 'string') {
        details.push(`mode=${data.mode}`);
      }
      if (typeof data.beforeMessages === 'number' && typeof data.afterMessages === 'number') {
        details.push(`messages=${data.beforeMessages}->${data.afterMessages}`);
      }
      break;
    case 'subagent_start':
      if (typeof data.taskId === 'string') {
        details.push(`taskId=${data.taskId}`);
      }
      if (typeof data.role === 'string') {
        details.push(`role=${data.role}`);
      }
      if (typeof data.allowWrite === 'boolean') {
        details.push(`allowWrite=${String(data.allowWrite)}`);
      }
      if (typeof data.task === 'string') {
        const preview = data.task.replace(/\s+/g, ' ').slice(0, 48);
        details.push(`task="${preview}"`);
      }
      break;
    case 'subagent_end':
      if (typeof data.taskId === 'string') {
        details.push(`taskId=${data.taskId}`);
      }
      if (typeof data.role === 'string') {
        details.push(`role=${data.role}`);
      }
      if (typeof data.success === 'boolean') {
        details.push(`success=${String(data.success)}`);
      }
      if (typeof data.durationMs === 'number') {
        details.push(`duration=${data.durationMs}ms`);
      }
      if (typeof data.totalTokens === 'number') {
        details.push(`tokens=${data.totalTokens}`);
      }
      if (typeof data.error === 'string' && data.error.length > 0) {
        details.push(`error="${data.error}"`);
      }
      break;
    case 'turn_end':
      if (typeof data.success === 'boolean') {
        details.push(`success=${String(data.success)}`);
      }
      if (typeof data.steps === 'number') {
        details.push(`steps=${data.steps}`);
      }
      if (typeof data.error === 'string') {
        details.push(`error="${data.error}"`);
      }
      break;
  }

  const suffix = details.length > 0 ? ' ' + details.join(' ') : '';
  return `[event] ${event.type} step=${event.step}${suffix}`;
}
