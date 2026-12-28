package io.github.x03b5.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.ToolRisk;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 将远端 MCP 工具适配为本地 {@link AgentTool}，统一纳入 {@code AgentLoop} 的
 * Hook 管道（{@code safety-guard} / {@code secret-redactor}）、权限审批、事件总线与审计日志。
 *
 * <p>命名空间格式：{@code mcp__<serverName>__<toolName>}；
 * 风险分级：{@code readOnlyHint == true} 映射为 {@link ToolRisk#READ_ONLY}，其余默认为 {@link ToolRisk#EXEC}。
 */
public final class McpToolAdapter implements AgentTool {
    private static final ToolSchema FALLBACK_SCHEMA = new ToolSchema("object", Map.of(), List.of(), true);

    private final String serverName;
    private final McpToolInfo info;
    private final McpStdioClient client;
    private final String fullName;

    public McpToolAdapter(String serverName, McpToolInfo info, McpStdioClient client) {
        this.serverName = Objects.requireNonNull(serverName, "serverName 不能为空");
        this.info = Objects.requireNonNull(info, "info 不能为空");
        this.client = Objects.requireNonNull(client, "client 不能为空");
        this.fullName = "mcp__" + serverName + "__" + info.name();
    }

    public String serverName() {
        return serverName;
    }

    public String originalName() {
        return info.name();
    }

    @Override
    public String name() {
        return fullName;
    }

    @Override
    public String description() {
        String base = info.description().isBlank() ? info.name() : info.description();
        return "[MCP:" + serverName + "] " + base;
    }

    @Override
    public ToolSchema inputSchema() {
        return FALLBACK_SCHEMA;
    }

    @Override
    public JsonNode rawInputSchema() {
        return info.inputSchema();
    }

    @Override
    public ToolRisk risk() {
        return info.readOnlyHint() ? ToolRisk.READ_ONLY : ToolRisk.EXEC;
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        McpStdioClient.CallResult result = client.callTool(info.name(), input);
        if (result.isError()) {
            throw new IOException(result.text().isBlank() ? "MCP 工具返回错误" : result.text());
        }
        return result.text();
    }
}
