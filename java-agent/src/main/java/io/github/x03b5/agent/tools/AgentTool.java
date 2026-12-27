package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Map;

/**
 * 最小工具接口：向模型声明名称、说明、JSON Schema，并在本机执行具体操作。
 */
public interface AgentTool {
    String name();
    String description();
    Map<String, Object> inputSchema();
    String execute(JsonNode input) throws IOException;
}
