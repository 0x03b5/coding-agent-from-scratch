package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 对工作目录内的 UTF-8 文本文件执行精确唯一文本替换。
 */
public final class EditFileTool implements AgentTool {
    private final Workspace workspace;

    public EditFileTool(Workspace workspace) {
        this.workspace = Objects.requireNonNull(workspace, "workspace 不能为空");
    }

    @Override
    public String name() {
        return "edit_file";
    }

    @Override
    public String description() {
        return "精确替换工作目录内 UTF-8 文本文件中的唯一匹配片段（old_text 必须非空且恰好出现一次）。需要用户审批。";
    }

    @Override
    public ToolRisk risk() {
        return ToolRisk.WRITE;
    }

    @Override
    public String approvalSummary(JsonNode input) {
        String path = input != null && input.path("path").isTextual() ? input.path("path").asText() : "<未提供>";
        int oldLen = input != null && input.path("old_text").isTextual() ? input.path("old_text").asText().length() : 0;
        int newLen = input != null && input.path("new_text").isTextual() ? input.path("new_text").asText().length() : 0;
        return "编辑文件 " + path + "（替换 " + oldLen + " 字符 → " + newLen + " 字符）";
    }

    @Override
    public ToolSchema inputSchema() {
        Map<String, ToolSchema.Property> props = new LinkedHashMap<>();
        props.put("path", new ToolSchema.Property("string", "相对工作目录的文件路径"));
        props.put("old_text", new ToolSchema.Property("string", "要替换的原始文本（必须非空且唯一匹配）"));
        props.put("new_text", new ToolSchema.Property("string", "替换后的新文本"));
        return new ToolSchema("object", props, List.of("path", "old_text", "new_text"), false);
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        if (input == null || !input.isObject()
                || !input.path("path").isTextual() || input.path("path").asText().isBlank()
                || !input.has("old_text") || !input.get("old_text").isTextual()
                || !input.has("new_text") || !input.get("new_text").isTextual()) {
            throw new IllegalArgumentException("需要字符串参数 path、old_text 和 new_text");
        }
        String rawPath = input.get("path").asText();
        String oldText = input.get("old_text").asText();
        String newText = input.get("new_text").asText();
        if (oldText.isEmpty()) {
            throw new IllegalArgumentException("old_text 不能为空字符串");
        }

        Path file = workspace.resolve(rawPath);
        if (!Files.exists(file)) {
            throw new IllegalArgumentException("文件不存在：" + rawPath);
        }
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("路径不是普通文件：" + rawPath);
        }

        String original;
        try {
            original = Files.readString(file, StandardCharsets.UTF_8);
        } catch (MalformedInputException e) {
            throw new IllegalArgumentException("文件不是有效的 UTF-8 文本：" + rawPath);
        }

        int first = original.indexOf(oldText);
        if (first < 0) {
            throw new IllegalArgumentException("未在文件中找到匹配文本：" + rawPath);
        }
        if (original.indexOf(oldText, first + 1) >= 0) {
            int matches = countMatches(original, oldText);
            throw new IllegalArgumentException("old_text 在文件中匹配了 " + matches + " 处，请提供更多上下文以保证唯一匹配");
        }

        String updated = original.substring(0, first) + newText + original.substring(first + oldText.length());
        Files.writeString(file, updated, StandardCharsets.UTF_8);
        return "已更新 " + workspace.relativePath(file) + "（替换 1 处）";
    }

    private static int countMatches(String text, String needle) {
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            count++;
            from += 1;
        }
        return count;
    }
}
