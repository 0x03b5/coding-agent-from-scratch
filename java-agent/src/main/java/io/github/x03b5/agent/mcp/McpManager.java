package io.github.x03b5.agent.mcp;

import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.tools.ToolRisk;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 统一管理已配置的 MCP stdio 服务器连接、工具发现与注册以及退出时的进程清理。
 */
public final class McpManager implements AutoCloseable {

    public record ServerStatus(
            String name,
            String command,
            String serverVersion,
            boolean connected,
            int toolCount,
            String error) {
    }

    public record RegisteredMcpTool(
            String serverName,
            String originalName,
            String fullName,
            ToolRisk risk,
            String description) {
    }

    private final List<McpStdioClient> clients = new ArrayList<>();
    private final List<ServerStatus> serverStatuses = new ArrayList<>();
    private final List<RegisteredMcpTool> registeredTools = new ArrayList<>();

    /** 连接单个 MCP Server 并将其暴露的工具注册到 {@link PluginManager}。失败时抛出 {@link IOException}。 */
    public synchronized ServerStatus connectServer(
            McpServerConfig config, Path workspaceRoot, PluginManager pluginManager) throws IOException {
        Objects.requireNonNull(config, "config 不能为空");
        Objects.requireNonNull(workspaceRoot, "workspaceRoot 不能为空");
        Objects.requireNonNull(pluginManager, "pluginManager 不能为空");

        McpStdioClient client = McpStdioClient.connect(config, workspaceRoot);
        try {
            List<McpToolInfo> discovered = client.listTools();
            List<RegisteredMcpTool> added = new ArrayList<>();
            for (McpToolInfo info : discovered) {
                var adapter = new McpToolAdapter(config.name(), info, client);
                pluginManager.registerTool(adapter);
                added.add(new RegisteredMcpTool(
                        config.name(), info.name(), adapter.name(), adapter.risk(), info.description()));
            }
            clients.add(client);
            registeredTools.addAll(added);
            ServerStatus status = new ServerStatus(
                    config.name(),
                    config.command(),
                    client.serverVersion(),
                    true,
                    added.size(),
                    "");
            serverStatuses.add(status);
            return status;
        } catch (IOException | RuntimeException e) {
            client.close();
            throw e;
        }
    }

    /** 依次连接配置列表中的全部 MCP Server；单个 Server 失败不会阻断其余 Server 与主 Agent 启动。 */
    public synchronized List<ServerStatus> connectAll(
            List<McpServerConfig> configs, Path workspaceRoot, PluginManager pluginManager) {
        if (configs == null || configs.isEmpty()) {
            return List.of();
        }
        List<ServerStatus> batch = new ArrayList<>();
        for (McpServerConfig config : configs) {
            try {
                batch.add(connectServer(config, workspaceRoot, pluginManager));
            } catch (IOException | RuntimeException e) {
                ServerStatus failed = new ServerStatus(
                        config.name(),
                        config.command(),
                        "",
                        false,
                        0,
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                serverStatuses.add(failed);
                batch.add(failed);
            }
        }
        return List.copyOf(batch);
    }

    public synchronized List<ServerStatus> listServers() {
        return List.copyOf(serverStatuses);
    }

    public synchronized List<RegisteredMcpTool> listTools() {
        return List.copyOf(registeredTools);
    }

    public synchronized int connectedServerCount() {
        return clients.size();
    }

    public synchronized String formatSummary() {
        if (serverStatuses.isEmpty()) {
            return "未连接任何 MCP Server（可在工作目录配置 .agent/mcp.json 或通过 --mcp-config <file> 加载）。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("MCP Servers（").append(serverStatuses.size()).append("）：\n");
        for (ServerStatus status : serverStatuses) {
            sb.append("  - ").append(status.name())
                    .append(" [").append(status.connected() ? "CONNECTED" : "FAILED").append(']');
            if (!status.serverVersion().isBlank()) {
                sb.append(" v").append(status.serverVersion());
            }
            sb.append(" | tools=").append(status.toolCount());
            if (!status.connected() && !status.error().isBlank()) {
                sb.append(" | error=").append(status.error());
            }
            sb.append('\n');
        }
        sb.append("MCP 工具（").append(registeredTools.size()).append("）：");
        if (registeredTools.isEmpty()) {
            sb.append(" 无");
        } else {
            for (RegisteredMcpTool tool : registeredTools) {
                sb.append("\n  - ").append(tool.fullName())
                        .append(" [").append(tool.risk()).append(']');
                if (!tool.description().isBlank()) {
                    sb.append("：").append(tool.description());
                }
            }
        }
        return sb.toString();
    }

    @Override
    public synchronized void close() {
        for (McpStdioClient client : clients) {
            try {
                client.close();
            } catch (RuntimeException ignored) {
            }
        }
        clients.clear();
    }
}
