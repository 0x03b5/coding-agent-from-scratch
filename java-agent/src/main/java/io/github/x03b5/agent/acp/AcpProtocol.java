package io.github.x03b5.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.Message;
import io.github.x03b5.agent.mcp.McpServerConfig;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ACP (Agent Client Protocol) v1 协议常量、消息构造与数据转换工具。
 */
public final class AcpProtocol {
    public static final String JSONRPC_VERSION = "2.0";
    public static final int PROTOCOL_VERSION = 1;

    public static final String AGENT_NAME = "java-agent";
    public static final String AGENT_TITLE = "Java Coding Agent";
    public static final String AGENT_VERSION = "0.7.0";

    // 标准 JSON-RPC 2.0 错误码
    public static final int ERR_PARSE = -32700;
    public static final int ERR_INVALID_REQUEST = -32600;
    public static final int ERR_METHOD_NOT_FOUND = -32601;
    public static final int ERR_INVALID_PARAMS = -32602;
    public static final int ERR_INTERNAL = -32603;

    // ACP stopReason 常量
    public static final String STOP_END_TURN = "end_turn";
    public static final String STOP_CANCELLED = "cancelled";
    public static final String STOP_MAX_TURN_REQUESTS = "max_turn_requests";

    // ACP 权限选项常量
    public static final String OPTION_ALLOW_ONCE = "allow_once";
    public static final String OPTION_ALLOW_ALWAYS = "allow_always";
    public static final String OPTION_REJECT_ONCE = "reject_once";

    private static final int MAX_TITLE_LENGTH = 60;

    private AcpProtocol() {
    }

    public static ObjectNode buildInitializeResult(ObjectMapper json) {
        ObjectNode result = json.createObjectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);

        ObjectNode agentInfo = json.createObjectNode();
        agentInfo.put("name", AGENT_NAME);
        agentInfo.put("title", AGENT_TITLE);
        agentInfo.put("version", AGENT_VERSION);
        result.set("agentInfo", agentInfo);

        ObjectNode promptCaps = json.createObjectNode();
        promptCaps.put("embeddedContext", true);
        promptCaps.put("image", false);
        promptCaps.put("audio", false);

        ObjectNode sessionCaps = json.createObjectNode();
        sessionCaps.set("list", json.createObjectNode());

        ObjectNode agentCaps = json.createObjectNode();
        agentCaps.put("loadSession", true);
        agentCaps.set("promptCapabilities", promptCaps);
        agentCaps.set("sessionCapabilities", sessionCaps);
        result.set("agentCapabilities", agentCaps);

        result.set("authMethods", json.createArrayNode());
        return result;
    }

    public static ArrayNode buildPermissionOptions(ObjectMapper json) {
        ArrayNode options = json.createArrayNode();
        options.add(permissionOption(json, OPTION_ALLOW_ONCE, "允许本次 (Allow once)", OPTION_ALLOW_ONCE));
        options.add(permissionOption(json, OPTION_ALLOW_ALWAYS, "本会话同类自动允许 (Always allow)", OPTION_ALLOW_ALWAYS));
        options.add(permissionOption(json, OPTION_REJECT_ONCE, "拒绝 (Reject)", OPTION_REJECT_ONCE));
        return options;
    }

    private static ObjectNode permissionOption(ObjectMapper json, String optionId, String name, String kind) {
        ObjectNode node = json.createObjectNode();
        node.put("optionId", optionId);
        node.put("name", name);
        node.put("kind", kind);
        return node;
    }

    /** 将内部工具名与风险级别映射为 ACP 标准工具类别（read / edit / execute / other）。 */
    public static String toolKind(String toolName, String riskName) {
        String name = toolName == null ? "" : toolName;
        return switch (name) {
            case "read_file", "list_files", "runtime_version" -> "read";
            case "write_file", "edit_file" -> "edit";
            case "shell" -> "execute";
            default -> {
                String risk = riskName == null ? "" : riskName;
                yield switch (risk) {
                    case "READ_ONLY" -> "read";
                    case "WRITE" -> "edit";
                    case "EXEC" -> "execute";
                    default -> "other";
                };
            }
        };
    }

    /**
     * 解析 ACP {@code session/prompt} 的 {@code prompt} 字段：
     * 支持标准内容块数组（{@code text}、{@code resource}、{@code resource_link}），同时防御性兼容纯字符串。
     */
    public static String extractPromptText(JsonNode promptNode) {
        if (promptNode == null || promptNode.isNull()) {
            return "";
        }
        if (promptNode.isTextual()) {
            return promptNode.asText().trim();
        }
        if (!promptNode.isArray()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (JsonNode block : promptNode) {
            if (block == null || !block.isObject()) {
                continue;
            }
            String type = block.path("type").asText("");
            switch (type) {
                case "text" -> {
                    String text = block.path("text").asText("");
                    if (!text.isBlank()) {
                        parts.add(text);
                    }
                }
                case "resource" -> {
                    JsonNode resource = block.path("resource");
                    String uri = resource.path("uri").asText("");
                    String text = resource.path("text").asText("");
                    if (!text.isBlank()) {
                        if (!uri.isBlank()) {
                            parts.add("[Embedded Resource: " + uri + "]\n" + text);
                        } else {
                            parts.add(text);
                        }
                    } else if (!uri.isBlank()) {
                        parts.add("[Embedded Resource: " + uri + "]");
                    }
                }
                case "resource_link" -> {
                    String uri = block.path("uri").asText("");
                    String name = block.path("name").asText("");
                    if (!uri.isBlank()) {
                        parts.add(name.isBlank()
                                ? "[Resource Link: " + uri + "]"
                                : "[Resource Link: " + name + " (" + uri + ")]");
                    }
                }
                default -> {
                    String fallback = block.path("text").asText("");
                    if (!fallback.isBlank()) {
                        parts.add(fallback);
                    }
                }
            }
        }
        return String.join("\n\n", parts).trim();
    }

    /**
     * 解析 ACP {@code session/new} 或 {@code session/load} 中可选的 {@code mcpServers} 字段。
     * 同时兼容 ACP 标准数组格式 {@code [{ name, command, args, env }]} 与 mcp.json 对象映射格式。
     */
    public static List<McpServerConfig> parseMcpServers(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        List<McpServerConfig> result = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (item == null || !item.isObject()) {
                    continue;
                }
                String name = item.path("name").asText("").trim();
                String command = item.path("command").asText("").trim();
                if (name.isEmpty() || command.isEmpty()) {
                    continue;
                }
                result.add(new McpServerConfig(
                        name,
                        command,
                        readStringList(item.get("args")),
                        readEnvMap(item.get("env")),
                        item.path("timeout_seconds").asInt(McpServerConfig.DEFAULT_TIMEOUT_SECONDS)));
            }
        } else if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String name = entry.getKey() == null ? "" : entry.getKey().trim();
                JsonNode item = entry.getValue();
                if (name.isEmpty() || item == null || !item.isObject()) {
                    continue;
                }
                String command = item.path("command").asText("").trim();
                if (command.isEmpty()) {
                    continue;
                }
                result.add(new McpServerConfig(
                        name,
                        command,
                        readStringList(item.get("args")),
                        readEnvMap(item.get("env")),
                        item.path("timeout_seconds").asInt(McpServerConfig.DEFAULT_TIMEOUT_SECONDS)));
            }
        }
        return List.copyOf(result);
    }

    /** 从会话消息列表中提取首条用户提问作为简短标题。 */
    public static String deriveTitle(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        for (Message msg : messages) {
            if (msg instanceof Message.UserMessage(String text) && text != null && !text.isBlank()) {
                String compact = text.replaceAll("\\s+", " ").trim();
                if (compact.length() <= MAX_TITLE_LENGTH) {
                    return compact;
                }
                return compact.substring(0, MAX_TITLE_LENGTH - 3) + "...";
            }
        }
        return "";
    }

    /** 将 JSON-RPC 2.0 请求 ID 归一化为稳定字符串键，用于匹配双向请求与响应。 */
    public static String idKey(JsonNode idNode) {
        if (idNode == null || idNode.isNull()) {
            return "";
        }
        if (idNode.isIntegralNumber()) {
            return "n:" + idNode.longValue();
        }
        if (idNode.isTextual()) {
            return "s:" + idNode.asText();
        }
        return idNode.toString();
    }

    private static List<String> readStringList(JsonNode argsNode) {
        if (argsNode == null || !argsNode.isArray()) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        for (JsonNode arg : argsNode) {
            if (arg != null && !arg.isNull()) {
                args.add(arg.asText());
            }
        }
        return List.copyOf(args);
    }

    private static Map<String, String> readEnvMap(JsonNode envNode) {
        if (envNode == null || envNode.isNull()) {
            return Map.of();
        }
        Map<String, String> env = new LinkedHashMap<>();
        if (envNode.isArray()) {
            // ACP 规范格式：[{ "name": "KEY", "value": "VAL" }]
            for (JsonNode pair : envNode) {
                if (pair != null && pair.isObject()) {
                    String key = pair.path("name").asText("");
                    if (!key.isBlank()) {
                        env.put(key, pair.path("value").asText(""));
                    }
                }
            }
        } else if (envNode.isObject()) {
            for (Map.Entry<String, JsonNode> entry : envNode.properties()) {
                if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                    env.put(entry.getKey(), entry.getValue().asText(""));
                }
            }
        }
        return env;
    }
}
