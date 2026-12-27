package io.github.x03b5.agent.events;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 同步发布/订阅生命周期事件总线。
 *
 * <p>特性：
 * <ul>
 *   <li>内置固定容量环形缓冲区（默认保留最近 50 条事件），供 {@code /events} 随时回溯；</li>
 *   <li>订阅返回可关闭/可运行的退订句柄（{@link Subscription}）；</li>
 *   <li>严格错误隔离：单个监听器抛出异常不会影响其他监听器，更不会拖垮 {@code AgentLoop}。</li>
 * </ul>
 */
public final class EventBus {
    public static final int DEFAULT_BUFFER_SIZE = 50;

    /**
     * 退订句柄：既可用于 try-with-resources，也可作为普通 {@link Runnable} 传递。
     */
    public interface Subscription extends AutoCloseable, Runnable {
        @Override
        void close();

        @Override
        default void run() {
            close();
        }
    }

    private final int bufferSize;
    private final Deque<AgentEvent> ringBuffer;
    private final CopyOnWriteArrayList<Consumer<AgentEvent>> listeners = new CopyOnWriteArrayList<>();

    public EventBus() {
        this(DEFAULT_BUFFER_SIZE);
    }

    public EventBus(int bufferSize) {
        if (bufferSize < 1) {
            throw new IllegalArgumentException("bufferSize 必须大于等于 1");
        }
        this.bufferSize = bufferSize;
        this.ringBuffer = new ArrayDeque<>(bufferSize);
    }

    public Subscription subscribe(Consumer<AgentEvent> listener) {
        Objects.requireNonNull(listener, "listener 不能为空");
        listeners.add(listener);
        AtomicBoolean active = new AtomicBoolean(true);
        return () -> {
            if (active.compareAndSet(true, false)) {
                listeners.remove(listener);
            }
        };
    }

    public void emit(AgentEvent event) {
        Objects.requireNonNull(event, "event 不能为空");
        synchronized (ringBuffer) {
            if (ringBuffer.size() >= bufferSize) {
                ringBuffer.pollFirst();
            }
            ringBuffer.addLast(event);
        }
        for (Consumer<AgentEvent> listener : listeners) {
            try {
                listener.accept(event);
            } catch (RuntimeException ignored) {
                // 隔离故障监听器，确保核心 AgentLoop 与后续监听器不受影响。
            }
        }
    }

    public List<AgentEvent> recentEvents() {
        return recentEvents(bufferSize);
    }

    public List<AgentEvent> recentEvents(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        synchronized (ringBuffer) {
            int size = ringBuffer.size();
            if (size == 0) {
                return List.of();
            }
            int skip = Math.max(0, size - limit);
            List<AgentEvent> result = new ArrayList<>(size - skip);
            int idx = 0;
            for (AgentEvent event : ringBuffer) {
                if (idx++ >= skip) {
                    result.add(event);
                }
            }
            return List.copyOf(result);
        }
    }

    public int listenerCount() {
        return listeners.size();
    }

    public int bufferSize() {
        return bufferSize;
    }

    public void clearHistory() {
        synchronized (ringBuffer) {
            ringBuffer.clear();
        }
    }
}
