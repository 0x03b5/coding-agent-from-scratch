package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.util.List;
import java.util.Map;

/**
 * 查询当前 Java 运行时版本（只读工具）。
 */
public final class RuntimeVersionTool implements AgentTool {
    @Override
    public String name() {
        return "runtime_version";
    }

    @Override
    public String description() {
        return "查询当前 Java 运行时版本。";
    }

    @Override
    public ToolSchema inputSchema() {
        return new ToolSchema("object", Map.of(), List.of(), false);
    }

    @Override
    public String execute(JsonNode input) {
        if (input == null || !input.isObject() || !input.isEmpty()) {
            throw new IllegalArgumentException("runtime_version 不接受任何参数");
        }
        return Runtime.version().toString();
    }
}
