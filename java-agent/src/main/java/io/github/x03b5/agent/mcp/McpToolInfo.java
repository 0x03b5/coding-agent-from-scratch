package io.github.x03b5.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.dto.ToolSchema;

/**
 * 通过 MCP {@code tools/list} 发现的远端工具元数据。
 */
public record McpToolInfo(
        String name,
        String description,
        JsonNode inputSchema,
        boolean readOnlyHint) {

    public McpToolInfo {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("MCP 工具名称不能为空");
        }
        name = name.trim();
        description = description == null ? "" : description.trim();
        inputSchema = normalizeSchema(inputSchema);
    }

    private static ObjectNode normalizeSchema(JsonNode raw) {
        if (raw == null || !raw.isObject()) {
            return ToolSchema.emptyObjectNode();
        }
        ObjectNode copy = raw.deepCopy();
        if (!copy.has("type") || !copy.get("type").isTextual()) {
            copy.put("type", "object");
        }
        if (!copy.has("properties") || !copy.get("properties").isObject()) {
            copy.set("properties", ToolSchema.emptyObjectNode().get("properties"));
        }
        return copy;
    }
}
