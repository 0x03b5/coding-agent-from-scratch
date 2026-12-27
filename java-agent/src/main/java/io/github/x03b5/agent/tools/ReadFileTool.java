package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.io.BufferedReader;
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
 * 读取工作目录内的 UTF-8 文本文件，带 1-based 行号输出，支持 offset/limit 与 16KB 安全截断。
 */
public final class ReadFileTool implements AgentTool {
    static final int DEFAULT_OFFSET = 1;
    static final int DEFAULT_LIMIT = 200;
    static final int MAX_BYTES = 16 * 1024;
    private final Workspace workspace;

    public ReadFileTool(Workspace workspace) {
        this.workspace = Objects.requireNonNull(workspace, "workspace 不能为空");
    }

    @Override
    public String name() {
        return "read_file";
    }

    @Override
    public String description() {
        return "读取工作目录内的 UTF-8 文本文件，返回带行号（如 1: ...）的内容，默认从第 1 行读取最多 200 行，单次最多 16KB。";
    }

    @Override
    public ToolSchema inputSchema() {
        Map<String, ToolSchema.Property> props = new LinkedHashMap<>();
        props.put("path", new ToolSchema.Property("string", "相对工作目录的文件路径"));
        props.put("offset", new ToolSchema.Property("integer", "起始行号（从 1 开始，默认 1）"));
        props.put("limit", new ToolSchema.Property("integer", "最多读取的行数（默认 200）"));
        return new ToolSchema("object", props, List.of("path"), false);
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        if (input == null || !input.isObject() || !input.path("path").isTextual() || input.path("path").asText().isBlank()) {
            throw new IllegalArgumentException("需要非空字符串参数 path");
        }
        String rawPath = input.get("path").asText();
        int offset = parsePositiveInt(input, "offset", DEFAULT_OFFSET);
        int limit = parsePositiveInt(input, "limit", DEFAULT_LIMIT);

        Path file = workspace.resolve(rawPath);
        if (!Files.exists(file)) {
            throw new IllegalArgumentException("文件不存在：" + rawPath);
        }
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("路径不是普通文件：" + rawPath);
        }

        StringBuilder out = new StringBuilder();
        int lineNumber = 0;
        int shownLines = 0;
        int lastShownLine = 0;
        int usedBytes = 0;
        boolean truncated = false;

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (lineNumber < offset) {
                    continue;
                }
                if (shownLines >= limit) {
                    truncated = true;
                    break;
                }
                String formatted = lineNumber + ": " + line;
                byte[] lineBytes = formatted.getBytes(StandardCharsets.UTF_8);
                int separatorBytes = shownLines == 0 ? 0 : 1;
                if (usedBytes + separatorBytes + lineBytes.length > MAX_BYTES) {
                    if (shownLines == 0) {
                        out.append(truncateUtf8(lineBytes, MAX_BYTES));
                        shownLines = 1;
                        lastShownLine = lineNumber;
                    }
                    truncated = true;
                    break;
                }
                if (shownLines > 0) {
                    out.append('\n');
                }
                out.append(formatted);
                usedBytes += separatorBytes + lineBytes.length;
                shownLines++;
                lastShownLine = lineNumber;
            }
        } catch (MalformedInputException e) {
            throw new IllegalArgumentException("文件不是有效的 UTF-8 文本：" + rawPath);
        }

        if (lineNumber == 0) {
            return "(空文件)";
        }
        if (shownLines == 0) {
            return "(起始行 " + offset + " 超出文件总行数 " + lineNumber + ")";
        }
        if (truncated) {
            out.append("\n...（输出已截断：已显示至第 ").append(lastShownLine)
                    .append(" 行，单次上限 ").append(limit).append(" 行 / 16KB，可通过 offset/limit 继续读取）");
        }
        return out.toString();
    }

    static int parsePositiveInt(JsonNode input, String field, int defaultValue) {
        if (!input.has(field) || input.get(field).isNull()) {
            return defaultValue;
        }
        JsonNode node = input.get(field);
        if (!node.isIntegralNumber() || node.asInt() < 1) {
            throw new IllegalArgumentException(field + " 必须是大于等于 1 的整数");
        }
        return node.asInt();
    }

    static String truncateUtf8(byte[] data, int maxBytes) {
        int len = Math.min(data.length, maxBytes);
        if (len < data.length) {
            int i = len;
            while (i > 0 && (data[i] & 0xC0) == 0x80) {
                i--;
            }
            if (i < len) {
                len = i;
            }
        }
        return new String(data, 0, len, StandardCharsets.UTF_8);
    }
}
