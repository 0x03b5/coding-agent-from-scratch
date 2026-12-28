package io.github.x03b5.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 加载标准 {@code .agent/mcp.json}（或 {@code --mcp-config <file>}）配置文件。
 *
 * <p>标准格式：
 * <pre>{@code
 * {
 *   "mcpServers": {
 *     "demo": {
 *       "command": "java",
 *       "args": ["-cp", "...", "io.github.x03b5.agent.mcp.McpDemoServer"],
 *       "env": { "FOO": "bar" },
 *       "timeout_seconds": 15
 *     }
 *   }
 * }
 * }</pre>
 */
public final class McpConfigLoader {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record LoadResult(Path source, List<McpServerConfig> servers) {
        public LoadResult {
            servers = List.copyOf(servers);
        }
    }

    private McpConfigLoader() {
    }

    /** 若工作目录存在 {@code .agent/mcp.json} 则自动加载。 */
    public static Optional<LoadResult> loadDefaultIfPresent(Path workspaceRoot) throws IOException {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot 不能为空");
        Path defaultFile = workspaceRoot.resolve(".agent").resolve("mcp.json");
        if (!Files.isRegularFile(defaultFile)) {
            return Optional.empty();
        }
        return Optional.of(load(defaultFile));
    }

    /** 从指定路径加载并校验 MCP 配置文件。 */
    public static LoadResult load(Path configFile) throws IOException {
        Objects.requireNonNull(configFile, "configFile 不能为空");
        Path normalized = configFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            throw new IOException("MCP 配置文件不存在：" + normalized);
        }

        JsonNode root = JSON.readTree(Files.readString(normalized, StandardCharsets.UTF_8));
        if (root == null || !root.isObject()) {
            throw new IOException("MCP 配置文件必须是 JSON 对象：" + normalized);
        }

        JsonNode serversNode = root.get("mcpServers");
        if (serversNode == null || serversNode.isNull()) {
            return new LoadResult(normalized, List.of());
        }
        if (!serversNode.isObject()) {
            throw new IOException("MCP 配置字段 mcpServers 必须是 JSON 对象：" + normalized);
        }

        List<McpServerConfig> servers = new ArrayList<>();
        for (var entry : serversNode.properties()) {
            String serverName = entry.getKey();
            JsonNode spec = entry.getValue();
            if (!spec.isObject()) {
                throw new IOException("MCP server[" + serverName + "] 配置必须是 JSON 对象");
            }
            String command = spec.path("command").asText("");
            if (command.isBlank()) {
                throw new IOException("MCP server[" + serverName + "] 缺少非空 command 字段");
            }

            List<String> args = new ArrayList<>();
            JsonNode argsNode = spec.get("args");
            if (argsNode != null && !argsNode.isNull()) {
                if (!argsNode.isArray()) {
                    throw new IOException("MCP server[" + serverName + "] 的 args 必须是数组");
                }
                for (JsonNode arg : argsNode) {
                    if (!arg.isTextual()) {
                        throw new IOException("MCP server[" + serverName + "] 的 args 元素必须是字符串");
                    }
                    args.add(arg.asText());
                }
            }

            Map<String, String> env = new LinkedHashMap<>();
            JsonNode envNode = spec.get("env");
            if (envNode != null && !envNode.isNull()) {
                if (!envNode.isObject()) {
                    throw new IOException("MCP server[" + serverName + "] 的 env 必须是 JSON 对象");
                }
                for (var envEntry : envNode.properties()) {
                    env.put(envEntry.getKey(), envEntry.getValue().asText(""));
                }
            }

            int timeoutSeconds = McpServerConfig.DEFAULT_TIMEOUT_SECONDS;
            if (spec.has("timeout_seconds") && spec.get("timeout_seconds").isIntegralNumber()) {
                timeoutSeconds = spec.get("timeout_seconds").asInt();
            } else if (spec.has("timeoutSeconds") && spec.get("timeoutSeconds").isIntegralNumber()) {
                timeoutSeconds = spec.get("timeoutSeconds").asInt();
            }

            try {
                servers.add(new McpServerConfig(serverName, command, args, env, timeoutSeconds));
            } catch (IllegalArgumentException e) {
                throw new IOException(e.getMessage(), e);
            }
        }
        return new LoadResult(normalized, servers);
    }
}
