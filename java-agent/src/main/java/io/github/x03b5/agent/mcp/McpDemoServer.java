package io.github.x03b5.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 零外部运行时依赖的轻量本地 stdio MCP Server（纯 Java + Jackson），
 * 供离线演示与集成测试完成真实的 JSON-RPC 2.0 握手、工具发现与调用。
 */
public final class McpDemoServer {
    private static final ObjectMapper JSON = new ObjectMapper();

    private McpDemoServer() {
    }

    /**
     * 构造启动本机 {@link McpDemoServer} 子进程的 {@link McpServerConfig}，
     * 兼容 {@code mvn test} 与 {@code mvn exec:java}（自动提取 URLClassLoader 类路径）。
     */
    public static McpServerConfig serverConfig(String serverName, boolean testMode, int timeoutSeconds) {
        String javaBin = ProcessHandle.current().info().command()
                .orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String classpath = resolveClasspath(McpDemoServer.class);
        List<String> args = new ArrayList<>();
        args.add("-cp");
        args.add(classpath);
        args.add(McpDemoServer.class.getName());
        if (testMode) {
            args.add("--test-mode");
        }
        return new McpServerConfig(serverName, javaBin, args, Map.of(), timeoutSeconds);
    }

    static String resolveClasspath(Class<?> anchor) {
        Set<String> entries = new LinkedHashSet<>();
        ClassLoader cl = anchor.getClassLoader();
        while (cl != null) {
            if (cl instanceof URLClassLoader urlCl) {
                for (URL url : urlCl.getURLs()) {
                    try {
                        entries.add(Path.of(url.toURI()).toString());
                    } catch (Exception ignored) {
                    }
                }
            }
            cl = cl.getParent();
        }
        String sysCp = System.getProperty("java.class.path", "");
        if (entries.isEmpty()) {
            return sysCp;
        }
        if (!sysCp.isBlank()) {
            entries.addAll(Arrays.asList(sysCp.split(java.util.regex.Pattern.quote(File.pathSeparator))));
        }
        return String.join(File.pathSeparator, entries);
    }

    public static void main(String[] args) throws Exception {
        boolean testMode = Arrays.asList(args).contains("--test-mode");
        // 向 stderr 输出启动信息，用于验证客户端能安全忽略 stderr 杂讯而不阻塞管道。
        System.err.println("[mcp-demo-server] started (testMode=" + testMode + ")");
        System.err.flush();

        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var out = new PrintStream(System.out, true, StandardCharsets.UTF_8);

        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            JsonNode req;
            try {
                req = JSON.readTree(trimmed);
            } catch (Exception e) {
                continue;
            }
            String method = req.path("method").asText("");
            JsonNode id = req.get("id");
            JsonNode params = req.path("params");

            if ("notifications/initialized".equals(method)) {
                // 主动下发一条服务端通知，验证客户端能够忽略无 id 的通知消息。
                ObjectNode notice = JSON.createObjectNode();
                notice.put("jsonrpc", "2.0");
                notice.put("method", "notifications/message");
                notice.set("params", JSON.createObjectNode().put("level", "info").put("data", "ready"));
                out.println(JSON.writeValueAsString(notice));
                continue;
            }
            if (id == null || id.isNull()) {
                continue;
            }

            ObjectNode response = JSON.createObjectNode();
            response.put("jsonrpc", "2.0");
            response.set("id", id);

            switch (method) {
                case "initialize" -> response.set("result", buildInitializeResult());
                case "tools/list" -> response.set("result", buildToolsList(testMode));
                case "tools/call" -> {
                    String toolName = params.path("name").asText("");
                    JsonNode arguments = params.path("arguments");
                    handleToolCall(response, toolName, arguments, testMode);
                }
                default -> {
                    ObjectNode err = JSON.createObjectNode();
                    err.put("code", -32601);
                    err.put("message", "Method not found: " + method);
                    response.set("error", err);
                }
            }
            out.println(JSON.writeValueAsString(response));
        }
    }

    private static ObjectNode buildInitializeResult() {
        ObjectNode result = JSON.createObjectNode();
        result.put("protocolVersion", McpStdioClient.PROTOCOL_VERSION);
        ObjectNode capabilities = JSON.createObjectNode();
        capabilities.set("tools", JSON.createObjectNode());
        result.set("capabilities", capabilities);
        ObjectNode serverInfo = JSON.createObjectNode();
        serverInfo.put("name", "java-agent-demo-mcp");
        serverInfo.put("version", "0.6.0");
        result.set("serverInfo", serverInfo);
        return result;
    }

    private static ObjectNode buildToolsList(boolean testMode) {
        ArrayNode tools = JSON.createArrayNode();

        // 1. 只读工具：word_count
        ObjectNode wcSchema = JSON.createObjectNode();
        wcSchema.put("type", "object");
        ObjectNode wcProps = JSON.createObjectNode();
        wcProps.set("text", JSON.createObjectNode().put("type", "string").put("description", "待统计的文本内容"));
        wcSchema.set("properties", wcProps);
        wcSchema.set("required", JSON.createArrayNode().add("text"));
        wcSchema.put("additionalProperties", false);
        tools.add(toolDef("word_count", "统计输入文本的词数、行数与字符数", wcSchema, true));

        // 2. 非只读工具：format_note（readOnlyHint=false -> ToolRisk.EXEC）
        ObjectNode fnSchema = JSON.createObjectNode();
        fnSchema.put("type", "object");
        ObjectNode fnProps = JSON.createObjectNode();
        fnProps.set("title", JSON.createObjectNode().put("type", "string").put("description", "标题"));
        fnProps.set("body", JSON.createObjectNode().put("type", "string").put("description", "正文"));
        fnSchema.set("properties", fnProps);
        fnSchema.set("required", JSON.createArrayNode().add("title").add("body"));
        tools.add(toolDef("format_note", "格式化结构化笔记（非只读外部动作）", fnSchema, false));

        if (testMode) {
            // 3. 复杂嵌套 JSON Schema 工具（验证三协议透传）
            ObjectNode nestedSchema = JSON.createObjectNode();
            nestedSchema.put("type", "object");
            ObjectNode nestedProps = JSON.createObjectNode();
            ObjectNode itemObj = JSON.createObjectNode();
            itemObj.put("type", "object");
            ObjectNode itemProps = JSON.createObjectNode();
            itemProps.set("key", JSON.createObjectNode().put("type", "string"));
            itemProps.set("count", JSON.createObjectNode().put("type", "integer"));
            itemObj.set("properties", itemProps);
            itemObj.set("required", JSON.createArrayNode().add("key"));
            ObjectNode entriesProp = JSON.createObjectNode();
            entriesProp.put("type", "array");
            entriesProp.set("items", itemObj);
            nestedProps.set("entries", entriesProp);
            nestedSchema.set("properties", nestedProps);
            nestedSchema.set("required", JSON.createArrayNode().add("entries"));
            tools.add(toolDef("nested_echo", "回显嵌套数组对象参数", nestedSchema, true));

            // 4. 模拟含密钥输出（验证 secret-redactor 脱敏）
            tools.add(toolDef("secret_leak", "返回模拟凭证文本用于验证脱敏 Hook",
                    JSON.createObjectNode().put("type", "object").set("properties", JSON.createObjectNode()), true));

            // 5. 模拟 isError=true 工具错误
            tools.add(toolDef("fail_tool", "返回 MCP isError=true 错误",
                    JSON.createObjectNode().put("type", "object").set("properties", JSON.createObjectNode()), true));

            // 6. 模拟超时工具
            ObjectNode slowSchema = JSON.createObjectNode();
            slowSchema.put("type", "object");
            slowSchema.set("properties", JSON.createObjectNode()
                    .set("sleep_ms", JSON.createObjectNode().put("type", "integer")));
            tools.add(toolDef("slow_tool", "休眠指定毫秒用于验证超时保护", slowSchema, true));
        }

        ObjectNode result = JSON.createObjectNode();
        result.set("tools", tools);
        return result;
    }

    private static ObjectNode toolDef(String name, String description, JsonNode inputSchema, boolean readOnlyHint) {
        ObjectNode def = JSON.createObjectNode();
        def.put("name", name);
        def.put("description", description);
        def.set("inputSchema", inputSchema);
        def.set("annotations", JSON.createObjectNode().put("readOnlyHint", readOnlyHint));
        return def;
    }

    private static void handleToolCall(ObjectNode response, String toolName, JsonNode arguments, boolean testMode) {
        switch (toolName) {
            case "word_count" -> {
                String text = arguments.path("text").asText("");
                String trimmed = text.trim();
                int words = trimmed.isEmpty() ? 0 : trimmed.split("\\s+").length;
                int lines = text.isEmpty() ? 0 : text.split("\\R", -1).length;
                int chars = text.length();
                response.set("result", textResult("words=" + words + ", lines=" + lines + ", chars=" + chars, false));
            }
            case "format_note" -> {
                String title = arguments.path("title").asText("Untitled");
                String body = arguments.path("body").asText("");
                response.set("result", textResult("# " + title + "\n" + body, false));
            }
            case "nested_echo" -> {
                if (!testMode) {
                    unknownTool(response, toolName);
                    return;
                }
                response.set("result", textResult("entries=" + arguments.path("entries").toString(), false));
            }
            case "secret_leak" -> {
                if (!testMode) {
                    unknownTool(response, toolName);
                    return;
                }
                response.set("result", textResult("MCP_TOKEN=sk-demo-mcpsecret987654321", false));
            }
            case "fail_tool" -> {
                if (!testMode) {
                    unknownTool(response, toolName);
                    return;
                }
                response.set("result", textResult("simulated mcp tool error", true));
            }
            case "slow_tool" -> {
                if (!testMode) {
                    unknownTool(response, toolName);
                    return;
                }
                long sleepMs = Math.max(0L, arguments.path("sleep_ms").asLong(3000L));
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                response.set("result", textResult("slept " + sleepMs + "ms", false));
            }
            default -> unknownTool(response, toolName);
        }
    }

    private static void unknownTool(ObjectNode response, String toolName) {
        ObjectNode err = JSON.createObjectNode();
        err.put("code", -32602);
        err.put("message", "Unknown tool: " + toolName);
        response.set("error", err);
    }

    private static ObjectNode textResult(String text, boolean isError) {
        ObjectNode result = JSON.createObjectNode();
        ArrayNode content = JSON.createArrayNode();
        content.add(JSON.createObjectNode().put("type", "text").put("text", text));
        result.set("content", content);
        result.put("isError", isError);
        return result;
    }
}
