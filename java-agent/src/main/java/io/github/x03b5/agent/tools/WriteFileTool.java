package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 在工作目录内创建或覆盖写入 UTF-8 文本文件（自动创建所需父目录）。
 */
public final class WriteFileTool implements AgentTool {
    private final Workspace workspace;

    public WriteFileTool(Workspace workspace) {
        this.workspace = Objects.requireNonNull(workspace, "workspace 不能为空");
    }

    @Override
    public String name() {
        return "write_file";
    }

    @Override
    public String description() {
        return "在工作目录内创建或覆盖写入 UTF-8 文本文件（自动创建父目录）。需要用户审批。";
    }

    @Override
    public ToolRisk risk() {
        return ToolRisk.WRITE;
    }

    @Override
    public String approvalSummary(JsonNode input) {
        String path = input != null && input.path("path").isTextual() ? input.path("path").asText() : "<未提供>";
        String content = input != null && input.path("content").isTextual() ? input.path("content").asText() : "";
        int bytes = content.getBytes(StandardCharsets.UTF_8).length;
        return "写入文件 " + path + "（" + bytes + " 字节，" + countLines(content) + " 行）";
    }

    @Override
    public ToolSchema inputSchema() {
        Map<String, ToolSchema.Property> props = new LinkedHashMap<>();
        props.put("path", new ToolSchema.Property("string", "相对工作目录的目标文件路径"));
        props.put("content", new ToolSchema.Property("string", "要写入的完整 UTF-8 文本内容"));
        return new ToolSchema("object", props, List.of("path", "content"), false);
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        if (input == null || !input.isObject()
                || !input.path("path").isTextual() || input.path("path").asText().isBlank()
                || !input.has("content") || !input.get("content").isTextual()) {
            throw new IllegalArgumentException("需要字符串参数 path（非空）和 content");
        }
        String rawPath = input.get("path").asText();
        String content = input.get("content").asText();

        Path file = workspace.resolve(rawPath);
        if (Files.isDirectory(file)) {
            throw new IllegalArgumentException("目标路径是目录，无法写入：" + rawPath);
        }
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Files.write(file, bytes);
        return "已写入 " + workspace.relativePath(file) + "（" + bytes.length + " 字节，" + countLines(content) + " 行）";
    }

    private static long countLines(String content) {
        return content.lines().count();
    }
}
