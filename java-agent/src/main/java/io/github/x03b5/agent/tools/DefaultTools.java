package io.github.x03b5.agent.tools;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * 统一创建第三阶段的 6 个内置工具（均绑定到同一个 {@link Workspace} 沙箱）。
 */
public final class DefaultTools {
    private DefaultTools() {
    }

    public static List<AgentTool> create(Path workspaceRoot) throws IOException {
        return create(new Workspace(workspaceRoot));
    }

    public static List<AgentTool> create(Workspace workspace) {
        return List.of(
                new RuntimeVersionTool(),
                new ListFilesTool(workspace),
                new ReadFileTool(workspace),
                new WriteFileTool(workspace),
                new EditFileTool(workspace),
                new ShellTool(workspace)
        );
    }

    /**
     * 仅返回只读内置工具（供只读子代理等受限场景使用）。
     */
    public static List<AgentTool> createReadOnly(Workspace workspace) {
        return List.of(
                new RuntimeVersionTool(),
                new ListFilesTool(workspace),
                new ReadFileTool(workspace)
        );
    }
}
