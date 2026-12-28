package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.io.IOException;

public interface AgentTool {
    String name();
    String description();
    ToolSchema inputSchema();
    String execute(JsonNode input) throws IOException;

    /**
     * 返回工具参数的完整 JSON Schema 树。
     * 默认由 {@link #inputSchema()} 序列化得到；需要表达嵌套数组/对象或外部 MCP 工具原始 Schema 时可直接覆写。
     */
    default JsonNode rawInputSchema() {
        ToolSchema schema = inputSchema();
        return schema == null ? ToolSchema.emptyObjectNode() : schema.toJsonNode();
    }

    default ToolRisk risk() {
        return ToolRisk.READ_ONLY;
    }

    default String approvalSummary(JsonNode input) {
        return name() + " " + (input == null ? "{}" : input.toString());
    }
}
