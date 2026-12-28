package io.github.x03b5.agent.acp;

import io.github.x03b5.agent.SessionStore;
import io.github.x03b5.agent.ToolApprover;
import io.github.x03b5.agent.mcp.McpServerConfig;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * ACP 会话工厂：负责按指定 {@code sessionId}、{@code cwd}、客户端附加 {@code mcpServers}、
 * 权限桥接 {@link ToolApprover} 与 {@link SessionStore} 装配完整的 {@link AcpSessionRuntime}。
 * 通过注入该工厂，真实 {@code --acp} 模式、离线回环演示与单元测试共享完全一致的 {@link AcpServer} 实现。
 */
@FunctionalInterface
public interface AcpSessionFactory {
    AcpSessionRuntime create(
            String sessionId,
            Path cwd,
            List<McpServerConfig> clientMcpServers,
            ToolApprover approver,
            SessionStore sessionStore) throws IOException;
}
