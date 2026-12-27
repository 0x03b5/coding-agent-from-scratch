package io.github.x03b5.agent.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.tools.ToolRisk;

/**
 * {@link AfterToolHook} 执行后上下文。
 */
public record ToolAfterContext(
        String sessionId,
        int step,
        String toolName,
        ToolRisk risk,
        JsonNode input,
        String output,
        boolean error,
        long durationMs) {
}
