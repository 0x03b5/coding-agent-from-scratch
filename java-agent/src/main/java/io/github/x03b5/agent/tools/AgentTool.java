package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.io.IOException;

public interface AgentTool {
    String name();
    String description();
    ToolSchema inputSchema();
    String execute(JsonNode input) throws IOException;

    default ToolRisk risk() {
        return ToolRisk.READ_ONLY;
    }

    default String approvalSummary(JsonNode input) {
        return name() + " " + (input == null ? "{}" : input.toString());
    }
}
