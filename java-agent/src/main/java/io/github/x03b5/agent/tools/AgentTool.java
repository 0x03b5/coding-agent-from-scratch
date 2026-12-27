package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.io.IOException;

public interface AgentTool {
    String name();
    String description();
    ToolSchema inputSchema();
    String execute(JsonNode input) throws IOException;
}
