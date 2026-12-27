package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

// 只允许两个固定的只读操作，模型传入的字符串不会交给 Shell。
public class CommandTool implements AgentTool {
    @Override
    public String name() {
        return "command";
    }

    @Override
    public String description() {
        return "list_files 列出当前工作目录的非隐藏文件和目录名（最多 50 项），java_version 查询 Java 版本。";
    }

    @Override
    public ToolSchema inputSchema() {
        var command = new ToolSchema.Property("string", "要执行的只读操作", List.of("list_files", "java_version"));
        return new ToolSchema("object", Map.of("command", command), List.of("command"), false);
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        if (!input.isObject() || input.size() != 1 || !input.path("command").isTextual()) {
            throw new IllegalArgumentException("需要一个字符串参数 command");
        }
        return switch (input.get("command").asText()) {
            case "java_version" -> Runtime.version().toString();
            case "list_files" -> {
                try (var paths = Files.list(Path.of("."))) {
                    yield paths.map(p -> p.getFileName().toString())
                            .filter(name -> !name.startsWith("."))
                            .limit(50).sorted().collect(Collectors.joining(", "));
                }
            }
            default -> throw new IllegalArgumentException("仅支持 list_files 和 java_version");
        };
    }
}
