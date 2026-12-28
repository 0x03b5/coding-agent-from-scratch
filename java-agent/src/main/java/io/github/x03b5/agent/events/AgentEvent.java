package io.github.x03b5.agent.events;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Agent 运行期生命周期事件，用于事件总线广播、/events 排查与观测追踪。
 */
public record AgentEvent(
        String type,
        String timestamp,
        String sessionId,
        int step,
        Map<String, Object> data) {

    public static final String TURN_START = "turn_start";
    public static final String LLM_REQUEST = "llm_request";
    public static final String LLM_RESPONSE = "llm_response";
    public static final String TOOL_BEFORE = "tool_before";
    public static final String TOOL_AFTER = "tool_after";
    public static final String COMPACTION = "compaction";
    public static final String TURN_END = "turn_end";
    public static final String SUBAGENT_START = "subagent_start";
    public static final String SUBAGENT_END = "subagent_end";

    public AgentEvent {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("事件类型不能为空");
        }
        timestamp = (timestamp == null || timestamp.isBlank()) ? Instant.now().toString() : timestamp;
        sessionId = sessionId == null ? "" : sessionId;
        step = Math.max(0, step);
        data = data == null || data.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(data));
    }

    public static AgentEvent of(String type, String sessionId, int step, Map<String, Object> data) {
        return new AgentEvent(type, Instant.now().toString(), sessionId, step, data);
    }

    public static AgentEvent of(String type, String sessionId, int step) {
        return of(type, sessionId, step, Map.of());
    }

    public String format() {
        StringBuilder sb = new StringBuilder();
        sb.append('[').append(timestamp).append("] ").append(type);
        if (!sessionId.isBlank()) {
            sb.append(" session=").append(sessionId);
        }
        sb.append(" step=").append(step);
        if (!data.isEmpty()) {
            String fields = data.entrySet().stream()
                    .map(e -> e.getKey() + "=" + Objects.toString(e.getValue()))
                    .collect(Collectors.joining(", "));
            sb.append(" {").append(fields).append('}');
        }
        return sb.toString();
    }
}
