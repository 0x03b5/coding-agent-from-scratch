package io.github.x03b5.agent.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.tools.ToolRisk;

/**
 * {@link BeforeToolHook} 执行前上下文。
 */
public record ToolHookContext(
        String sessionId,
        int step,
        String toolName,
        ToolRisk risk,
        JsonNode input) {
}
