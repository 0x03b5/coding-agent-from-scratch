package io.github.x03b5.agent.acp;

import io.github.x03b5.agent.Agent;
import io.github.x03b5.agent.mcp.McpManager;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 单个 ACP 会话持有的运行期资源：绑定的 {@link Agent}、规范化工作目录与会话级 {@link McpManager}。
 */
public final class AcpSessionRuntime implements AutoCloseable {
    private final Agent agent;
    private final Path cwd;
    private final McpManager mcpManager;

    public AcpSessionRuntime(Agent agent, Path cwd, McpManager mcpManager) {
        this.agent = Objects.requireNonNull(agent, "agent 不能为空");
        this.cwd = Objects.requireNonNull(cwd, "cwd 不能为空").toAbsolutePath().normalize();
        this.mcpManager = mcpManager;
    }

    public AcpSessionRuntime(Agent agent, Path cwd) {
        this(agent, cwd, null);
    }

    public Agent agent() {
        return agent;
    }

    public Path cwd() {
        return cwd;
    }

    public McpManager mcpManager() {
        return mcpManager;
    }

    @Override
    public void close() {
        if (mcpManager != null) {
            try {
                mcpManager.close();
            } catch (RuntimeException ignored) {
            }
        }
    }
}
