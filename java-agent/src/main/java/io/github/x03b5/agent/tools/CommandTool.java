package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 受控只读示例工具：仅允许 list_files 和 java_version，不执行任意 Shell 命令。
 */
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
    public Map<String, Object> inputSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "command", Map.of(
                                "type", "string",
                                "description", "要执行的只读操作",
                                "enum", List.of("list_files", "java_version")
                        )
                ),
                "required", List.of("command"),
                "additionalProperties", false
        );
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        if (input == null || !input.isObject() || input.size() != 1 || !input.path("command").isTextual()) {
            throw new IllegalArgumentException("需要一个字符串参数 command");
        }
        return switch (input.get("command").asText()) {
            case "java_version" -> Runtime.version().toString();
            case "list_files" -> {
                try (var paths = Files.list(Path.of("."))) {
                    yield paths.map(p -> p.getFileName().toString())
                            .filter(name -> !name.startsWith("."))
                            .sorted()
                            .limit(50)
                            .collect(Collectors.joining(", "));
                }
            }
            default -> throw new IllegalArgumentException("仅支持 list_files 和 java_version");
        };
    }
}
