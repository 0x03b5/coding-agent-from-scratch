package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.mcp.McpConfigLoader;
import io.github.x03b5.agent.mcp.McpDemoServer;
import io.github.x03b5.agent.mcp.McpManager;
import io.github.x03b5.agent.mcp.McpServerConfig;
import io.github.x03b5.agent.mcp.McpStdioClient;
import io.github.x03b5.agent.mcp.McpToolInfo;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.plugins.SecretRedactorPlugin;
import io.github.x03b5.agent.subagent.RunParallelTasksTool;
import io.github.x03b5.agent.subagent.SubAgentRunner;
import io.github.x03b5.agent.subagent.TaskScheduler;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.DefaultTools;
import io.github.x03b5.agent.tools.ToolRisk;
import io.github.x03b5.agent.tools.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 Stage 6 MCP（stdio JSON-RPC 2.0）核心能力：
 * <ul>
 *   <li>真实子进程 stdio 握手（initialize → notifications/initialized → tools/list → tools/call）；</li>
 *   <li>.agent/mcp.json 自动与显式加载；</li>
 *   <li>readOnlyHint 风险分类（READ_ONLY vs EXEC）、审批、secret-redactor 脱敏、事件与审计；</li>
 *   <li>MCP 工具错误（isError）、调用超时与 close() 清理；</li>
 *   <li>三大官方 SDK 协议（OpenAI Chat / Responses / Anthropic）透传任意嵌套 JSON Schema。</li>
 * </ul>
 */
class McpClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void stdioRoundTripDiscoversToolsCallsThemHandlesErrorsTimeoutAndClosesCleanly(@TempDir Path tempDir)
            throws Exception {
        McpServerConfig config = McpDemoServer.serverConfig("demo", true, 2);
        McpStdioClient client = McpStdioClient.connect(config, tempDir);
        try {
            assertTrue(client.isAlive());
            assertEquals("java-agent-demo-mcp", client.serverName());
            assertEquals("0.6.0", client.serverVersion());

            List<McpToolInfo> tools = client.listTools();
            assertTrue(tools.size() >= 6);
            McpToolInfo wordCount = tools.stream().filter(t -> "word_count".equals(t.name())).findFirst().orElseThrow();
            McpToolInfo formatNote = tools.stream().filter(t -> "format_note".equals(t.name())).findFirst().orElseThrow();
            assertTrue(wordCount.readOnlyHint());
            assertFalse(formatNote.readOnlyHint());

            // 1. 正常调用
            McpStdioClient.CallResult wc = client.callTool("word_count",
                    JSON.createObjectNode().put("text", "one two three\nfour"));
            assertFalse(wc.isError());
            assertEquals("words=4, lines=2, chars=18", wc.text());

            // 2. isError=true
            McpStdioClient.CallResult failed = client.callTool("fail_tool", JSON.createObjectNode());
            assertTrue(failed.isError());
            assertEquals("simulated mcp tool error", failed.text());

            // 3. 超时保护（timeoutSeconds=2，休眠 4500ms）
            IOException timeoutErr = assertThrows(IOException.class,
                    () -> client.callTool("slow_tool", JSON.createObjectNode().put("sleep_ms", 4500)));
            assertTrue(timeoutErr.getMessage().contains("超时"), timeoutErr.getMessage());
        } finally {
            client.close();
        }
        assertFalse(client.isAlive());
        // 关闭后再调用应快速报错
        assertThrows(IOException.class, () -> client.listTools());
    }

    @Test
    void loadsStandardMcpJsonAndConnectsViaMcpManagerWithHooksApproverEventsAndAudit(@TempDir Path tempDir)
            throws Exception {
        McpServerConfig demoSpec = McpDemoServer.serverConfig("demo", true, 15);
        Path agentDir = tempDir.resolve(".agent");
        Files.createDirectories(agentDir);

        ObjectNode serverJson = JSON.createObjectNode();
        serverJson.put("command", demoSpec.command());
        ArrayNode argsNode = JSON.createArrayNode();
        demoSpec.args().forEach(argsNode::add);
        serverJson.set("args", argsNode);
        serverJson.set("env", JSON.createObjectNode().put("MCP_TEST_FLAG", "1"));
        serverJson.put("timeout_seconds", 10);

        ObjectNode root = JSON.createObjectNode();
        root.set("mcpServers", JSON.createObjectNode().set("demo", serverJson));
        Files.writeString(agentDir.resolve("mcp.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root),
                StandardCharsets.UTF_8);

        Optional<McpConfigLoader.LoadResult> loaded = McpConfigLoader.loadDefaultIfPresent(tempDir);
        assertTrue(loaded.isPresent());
        assertEquals(1, loaded.get().servers().size());
        assertEquals(10, loaded.get().servers().getFirst().timeoutSeconds());
        assertEquals(Map.of("MCP_TEST_FLAG", "1"), loaded.get().servers().getFirst().env());

        Path auditFile = tempDir.resolve("audit.jsonl");
        var auditLogger = new JsonlAuditLogger(auditFile);
        var eventBus = new EventBus();
        var hookRegistry = new HookRegistry();
        var pluginManager = new PluginManager(DefaultTools.create(tempDir), eventBus, hookRegistry);
        pluginManager.register(new SecretRedactorPlugin());

        AtomicInteger approvalCalls = new AtomicInteger();
        ToolApprover approver = req -> {
            approvalCalls.incrementAndGet();
            // 拒绝非只读 MCP 工具 format_note，验证权限边界生效
            return ApprovalDecision.DENY;
        };

        try (var mcpManager = new McpManager()) {
            mcpManager.connectAll(loaded.get().servers(), tempDir, pluginManager);

            assertEquals(1, mcpManager.connectedServerCount());
            assertTrue(mcpManager.listServers().getFirst().connected());

            Map<String, ToolRisk> riskByName = new java.util.HashMap<>();
            mcpManager.listTools().forEach(t -> riskByName.put(t.fullName(), t.risk()));
            assertEquals(ToolRisk.READ_ONLY, riskByName.get("mcp__demo__word_count"));
            assertEquals(ToolRisk.EXEC, riskByName.get("mcp__demo__format_note"));
            assertEquals(ToolRisk.READ_ONLY, riskByName.get("mcp__demo__secret_leak"));

            LlmClient mockLlm = (messages, tools) -> switch (messages.size()) {
                case 2 -> new AssistantMessage("测试 MCP 工具链", List.of(
                        new ToolCall("m1", "mcp__demo__word_count", JSON.createObjectNode().put("text", "hello mcp world")),
                        new ToolCall("m2", "mcp__demo__secret_leak", JSON.createObjectNode()),
                        new ToolCall("m3", "mcp__demo__format_note", JSON.createObjectNode().put("title", "t").put("body", "b")),
                        new ToolCall("m4", "mcp__demo__fail_tool", JSON.createObjectNode())
                ));
                case 4 -> {
                    var results = ((ToolResults) messages.get(3)).results();
                    // m1: READ_ONLY 自动执行成功
                    assertFalse(results.get(0).error());
                    assertEquals("words=3, lines=1, chars=15", results.get(0).content());

                    // m2: secret-redactor 将 MCP 返回的 sk-demo-... 脱敏为 [REDACTED]
                    assertFalse(results.get(1).error());
                    assertEquals("MCP_TOKEN=[REDACTED]", results.get(1).content());

                    // m3: EXEC 触发审批并被拒绝
                    assertTrue(results.get(2).error());
                    assertTrue(results.get(2).content().contains("用户拒绝了本次工具调用（mcp__demo__format_note）"));

                    // m4: isError=true 被包装为工具执行失败
                    assertTrue(results.get(3).error());
                    assertTrue(results.get(3).content().contains("simulated mcp tool error"));

                    yield new AssistantMessage("MCP 全链路验证完成");
                }
                default -> throw new AssertionError("意外请求");
            };

            var agent = new Agent(mockLlm, pluginManager, approver, auditLogger,
                    new ContextCompactor(), null, "mcp-sess", "demo", "mock");
            List<Message> history = agent.send("运行 MCP 测试");
            assertEquals("MCP 全链路验证完成", ((AssistantMessage) history.getLast()).message());

            // 仅非只读的 format_note 触发了 1 次审批
            assertEquals(1, approvalCalls.get());

            // 审计日志与事件总线均记录了 MCP 工具调用
            List<String> auditLines = Files.readAllLines(auditFile);
            assertEquals(4, auditLines.size());
            assertTrue(auditLines.get(0).contains("mcp__demo__word_count"));
            assertTrue(auditLines.get(2).contains("mcp__demo__format_note"));
            assertTrue(auditLines.get(2).contains("\"DENY\""));

            List<AgentEvent> toolAfter = eventBus.recentEvents(50).stream()
                    .filter(e -> AgentEvent.TOOL_AFTER.equals(e.type()))
                    .toList();
            assertEquals(4, toolAfter.size());
            assertEquals("mcp__demo__word_count", toolAfter.get(0).data().get("tool"));
            assertTrue(mcpManager.formatSummary().contains("mcp__demo__word_count"));
        }
    }

    @Test
    void allThreeSdkProtocolsSerializeNestedMcpAndParallelTaskSchemas(@TempDir Path tempDir) throws Exception {
        var chatReq = new CopyOnWriteArrayList<JsonNode>();
        var responsesReq = new CopyOnWriteArrayList<JsonNode>();
        var anthropicReq = new CopyOnWriteArrayList<JsonNode>();

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            chatReq.add(JSON.readTree(exchange.getRequestBody()));
            writeJson(exchange, """
                    {
                      "id": "chatcmpl-schema",
                      "object": "chat.completion",
                      "created": 1700000000,
                      "model": "test-model",
                      "choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": "ok"}}]
                    }
                    """);
        });
        server.createContext("/v1/responses", exchange -> {
            responsesReq.add(JSON.readTree(exchange.getRequestBody()));
            writeJson(exchange, """
                    {
                      "id": "resp-schema",
                      "object": "response",
                      "created_at": 1700000000,
                      "status": "completed",
                      "model": "test-model",
                      "output": [{"type": "message", "id": "m1", "status": "completed", "role": "assistant", "content": [{"type": "output_text", "text": "ok", "annotations": []}]}]
                    }
                    """);
        });
        server.createContext("/v1/messages", exchange -> {
            anthropicReq.add(JSON.readTree(exchange.getRequestBody()));
            writeJson(exchange, """
                    {
                      "id": "msg-schema",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-test",
                      "stop_reason": "end_turn",
                      "content": [{"type": "text", "text": "ok"}],
                      "usage": {"input_tokens": 5, "output_tokens": 2}
                    }
                    """);
        });
        server.start();

        var pluginManager = new PluginManager(List.of(), new EventBus(), new HookRegistry());
        try (var mcpManager = new McpManager()) {
            mcpManager.connectServer(McpDemoServer.serverConfig("demo", true, 15), tempDir, pluginManager);
            AgentTool nestedMcpTool = pluginManager.tools().stream()
                    .filter(t -> "mcp__demo__nested_echo".equals(t.name()))
                    .findFirst()
                    .orElseThrow();
            var dummyRunner = new SubAgentRunner((m, t) -> new AssistantMessage("ok"),
                    new Workspace(tempDir), ToolApprover.DENY_ALL, AuditLogger.NOOP, new EventBus(), new HookRegistry());
            AgentTool parallelTool = new RunParallelTasksTool(new TaskScheduler(dummyRunner, 2));
            List<AgentTool> tools = List.of(nestedMcpTool, parallelTool);

            URI baseV1 = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            new OpenAiChatClient(baseV1, "k", "test-model", Duration.ofSeconds(10), 0)
                    .chat(List.of(new UserMessage("hi")), tools);
            new OpenAiResponsesClient(baseV1, "k", "test-model", Duration.ofSeconds(10), 0)
                    .chat(List.of(new UserMessage("hi")), tools);
            new AnthropicClient(baseV1, "k", "claude-test", Duration.ofSeconds(10), 0)
                    .chat(List.of(new UserMessage("hi")), tools);

            // 验证 OpenAI Chat Completions 完整保留嵌套数组对象 Schema
            assertEquals("array", chatReq.getFirst().at("/tools/0/function/parameters/properties/entries/type").asText());
            assertEquals("string", chatReq.getFirst().at("/tools/0/function/parameters/properties/entries/items/properties/key/type").asText());
            assertEquals("array", chatReq.getFirst().at("/tools/1/function/parameters/properties/tasks/type").asText());
            assertEquals("object", chatReq.getFirst().at("/tools/1/function/parameters/properties/tasks/items/type").asText());

            // 验证 OpenAI Responses 完整保留嵌套数组对象 Schema
            assertEquals("array", responsesReq.getFirst().at("/tools/0/parameters/properties/entries/type").asText());
            assertEquals("integer", responsesReq.getFirst().at("/tools/0/parameters/properties/entries/items/properties/count/type").asText());
            assertEquals("array", responsesReq.getFirst().at("/tools/1/parameters/properties/tasks/type").asText());
            assertEquals("string", responsesReq.getFirst().at("/tools/1/parameters/properties/tasks/items/properties/task/type").asText());

            // 验证 Anthropic Messages 完整保留嵌套数组对象 Schema
            assertEquals("array", anthropicReq.getFirst().at("/tools/0/input_schema/properties/entries/type").asText());
            assertEquals("string", anthropicReq.getFirst().at("/tools/0/input_schema/properties/entries/items/properties/key/type").asText());
            assertEquals("array", anthropicReq.getFirst().at("/tools/1/input_schema/properties/tasks/type").asText());
            assertEquals("object", anthropicReq.getFirst().at("/tools/1/input_schema/properties/tasks/items/type").asText());
            assertFalse(anthropicReq.getFirst().at("/tools/1/input_schema/additionalProperties").asBoolean());
        } finally {
            server.stop(0);
        }
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
