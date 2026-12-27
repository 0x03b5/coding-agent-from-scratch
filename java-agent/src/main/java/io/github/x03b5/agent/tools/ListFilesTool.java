package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 列出工作目录内指定目录的非隐藏文件和子目录（最多 50 项，按字典序排列，目录追加 "/"）。
 */
public final class ListFilesTool implements AgentTool {
    static final int MAX_ENTRIES = 50;
    private final Workspace workspace;

    public ListFilesTool(Workspace workspace) {
        this.workspace = Objects.requireNonNull(workspace, "workspace 不能为空");
    }

    @Override
    public String name() {
        return "list_files";
    }

    @Override
    public String description() {
        return "列出工作目录内指定目录的非隐藏文件和子目录（最多 50 项，按字典序排列，目录以 / 结尾）。";
    }

    @Override
    public ToolSchema inputSchema() {
        var pathProp = new ToolSchema.Property("string", "相对工作目录的子目录路径，默认 '.'");
        return new ToolSchema("object", Map.of("path", pathProp), List.of(), false);
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        if (input == null || !input.isObject()) {
            throw new IllegalArgumentException("参数必须是 JSON 对象");
        }
        String rawPath = ".";
        if (input.has("path") && !input.get("path").isNull()) {
            if (!input.get("path").isTextual()) {
                throw new IllegalArgumentException("path 必须是字符串");
            }
            String candidate = input.get("path").asText();
            if (!candidate.isBlank()) {
                rawPath = candidate;
            }
        }
        Path dir = workspace.resolve(rawPath);
        if (!Files.exists(dir)) {
            throw new IllegalArgumentException("目录不存在：" + rawPath);
        }
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("路径不是目录：" + rawPath);
        }
        List<String> entries;
        try (var stream = Files.list(dir)) {
            entries = stream
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .map(p -> {
                        String name = p.getFileName().toString();
                        return Files.isDirectory(p) ? name + "/" : name;
                    })
                    .sorted()
                    .toList();
        }
        if (entries.isEmpty()) {
            return "(空目录)";
        }
        if (entries.size() <= MAX_ENTRIES) {
            return String.join("\n", entries);
        }
        return String.join("\n", entries.subList(0, MAX_ENTRIES))
                + "\n...（共 " + entries.size() + " 项，仅显示前 " + MAX_ENTRIES + " 项）";
    }
}
