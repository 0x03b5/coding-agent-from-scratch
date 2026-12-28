package io.github.x03b5.agent.mcp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 单个 stdio MCP Server 的启动与超时配置。
 */
public record McpServerConfig(
        String name,
        String command,
        List<String> args,
        Map<String, String> env,
        int timeoutSeconds) {

    public static final int DEFAULT_TIMEOUT_SECONDS = 15;
    public static final int MAX_TIMEOUT_SECONDS = 120;
    private static final Pattern VALID_SERVER_NAME = Pattern.compile("[A-Za-z0-9._-]+");

    public McpServerConfig {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("MCP server 名称不能为空");
        }
        name = name.trim();
        if (!VALID_SERVER_NAME.matcher(name).matches() || name.contains("__")) {
            throw new IllegalArgumentException("MCP server 名称不合法（仅允许字母、数字、._- 且不能含 __）：" + name);
        }
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("MCP server[" + name + "] 缺少 command");
        }
        command = command.trim();
        args = args == null ? List.of() : List.copyOf(args);
        env = env == null || env.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(env));
        timeoutSeconds = timeoutSeconds <= 0
                ? DEFAULT_TIMEOUT_SECONDS
                : Math.min(timeoutSeconds, MAX_TIMEOUT_SECONDS);
    }

    public McpServerConfig(String name, String command, List<String> args) {
        this(name, command, args, Map.of(), DEFAULT_TIMEOUT_SECONDS);
    }
}
