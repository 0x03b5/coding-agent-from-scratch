package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.acp.AcpServer;
import io.github.x03b5.agent.acp.AcpServerConfig;
import io.github.x03b5.agent.acp.AcpSessionFactory;
import io.github.x03b5.agent.acp.AcpSessionRuntime;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.plugins.SafetyGuardPlugin;
import io.github.x03b5.agent.plugins.SecretRedactorPlugin;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.DefaultTools;
import io.github.x03b5.agent.tools.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 Stage 7 标准 ACP (Agent Client Protocol) v1 双向 stdio JSON-RPC 2.0 服务端核心能力：
 * <ul>
 *   <li>{@code initialize} 协议版本协商与能力声明；</li>
 *   <li>{@code session/new} → {@code session/prompt}（含嵌入式 resource 上下文、流式 {@code agent_message_chunk}、
 *       {@code tool_call}、{@code tool_call_update}、{@code stopReason}）；</li>
 *   <li>双向 {@code session/request_permission}：{@code allow_once}、{@code allow_always}（同类跳过重复审批）、
 *       {@code reject_once} / {@code cancelled} / 未知 {@code optionId}（严格 fail-closed，不产生文件副作用）；</li>
 *   <li>跨全新 {@link AcpServer} 实例的 {@code session/list} 与 {@code session/load}（历史回放 + 续聊）；</li>
 *   <li>{@code session/cancel} 实时中断挂起的权限审批并返回 {@code stopReason = "cancelled"}，回滚未提交状态且不污染磁盘会话；</li>
 *   <li>{@code session/close}、{@code max_turn_requests}、未知方法 {@code -32601}、非法 JSON {@code -32700}、
 *       参数错误 {@code -32602} 与 {@code --acp} CLI 参数解析。</li>
 * </ul>
 */
class AcpServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 便于测试使用的内存双向管道客户端，直接驱动真实 {@link AcpServer}。 */
    private static final class TestHarness implements AutoCloseable {
        final PrintWriter writer;
        final BufferedReader reader;
        final Thread serverThread;

        TestHarness(Path workspace, Path sessionDir, boolean autoApprove, AcpSessionFactory factory) throws IOException {
            var c2sOut = new PipedOutputStream();
            var sIn = new PipedInputStream(c2sOut, 65536);
            var sOut = new PipedOutputStream();
            var s2cIn = new PipedInputStream(sOut, 65536);

            var config = new AcpServerConfig(workspace, sessionDir, autoApprove, Duration.ofSeconds(10), System.err);
            var server = new AcpServer(sIn, sOut, config, factory);
            this.serverThread = Thread.ofVirtual().name("test-acp-server").start(server::run);
            this.writer = new PrintWriter(new OutputStreamWriter(c2sOut, StandardCharsets.UTF_8), true);
            this.reader = new BufferedReader(new InputStreamReader(s2cIn, StandardCharsets.UTF_8));
        }

        void sendRaw(String line) {
            writer.println(line);
        }

        void sendRequest(int id, String method, ObjectNode params) throws IOException {
            ObjectNode req = JSON.createObjectNode();
            req.put("jsonrpc", "2.0");
            req.put("id", id);
            req.put("method", method);
            if (params != null) {
                req.set("params", params);
            }
            writer.println(JSON.writeValueAsString(req));
        }

        void sendNotification(String method, ObjectNode params) throws IOException {
            ObjectNode notif = JSON.createObjectNode();
            notif.put("jsonrpc", "2.0");
            notif.put("method", method);
            if (params != null) {
                notif.set("params", params);
            }
            writer.println(JSON.writeValueAsString(notif));
        }

        void sendPermissionSelected(JsonNode reqId, String optionId) throws IOException {
            ObjectNode outcome = JSON.createObjectNode()
                    .put("outcome", "selected")
                    .put("optionId", optionId);
            ObjectNode resp = JSON.createObjectNode().put("jsonrpc", "2.0");
            resp.set("id", reqId);
            resp.set("result", JSON.createObjectNode().set("outcome", outcome));
            writer.println(JSON.writeValueAsString(resp));
        }

        void sendPermissionCancelled(JsonNode reqId) throws IOException {
            ObjectNode outcome = JSON.createObjectNode().put("outcome", "cancelled");
            ObjectNode resp = JSON.createObjectNode().put("jsonrpc", "2.0");
            resp.set("id", reqId);
            resp.set("result", JSON.createObjectNode().set("outcome", outcome));
            writer.println(JSON.writeValueAsString(resp));
        }

        JsonNode readFrame() throws IOException {
            String line = reader.readLine();
            assertNotNull(line, "服务端意外关闭连接");
            return JSON.readTree(line);
        }

        @Override
        public void close() throws Exception {
            writer.close();
            serverThread.join(5000);
            assertFalse(serverThread.isAlive(), "AcpServer 应在 stdin 关闭后及时退出");
            reader.close();
        }
    }

    private static AcpSessionFactory factoryWith(LlmClient llm) {
        return factoryWith(llm, 12);
    }

    private static AcpSessionFactory factoryWith(LlmClient llm, int maxSteps) {
        return (sessionId, cwd, clientMcp, approver, store) -> {
            Workspace ws = new Workspace(cwd);
            var bus = new EventBus();
            var hooks = new HookRegistry();
            var pm = new PluginManager(DefaultTools.create(ws), bus, hooks);
            pm.register(new SafetyGuardPlugin());
            pm.register(new SecretRedactorPlugin());
            var agent = new Agent(llm, pm, approver, AuditLogger.NOOP,
                    new ContextCompactor(), store, sessionId, "test", "mock-model", null, maxSteps);
            return new AcpSessionRuntime(agent, ws.root());
        };
    }

    @Test
    void initializeNegotiatesProtocolVersionAndCapabilities(@TempDir Path tempDir) throws Exception {
        LlmClient llm = (m, t) -> new AssistantMessage("ok");
        try (var h = new TestHarness(tempDir, tempDir.resolve(".sessions"), false, factoryWith(llm))) {
            h.sendRequest(1, "initialize", JSON.createObjectNode().put("protocolVersion", 1));
            JsonNode resp = h.readFrame();

            assertEquals("2.0", resp.get("jsonrpc").asText());
            assertEquals(1, resp.get("id").asInt());
            JsonNode result = resp.get("result");
            assertEquals(1, result.get("protocolVersion").asInt());
            assertEquals("java-agent", result.at("/agentInfo/name").asText());
            assertEquals("Java Coding Agent", result.at("/agentInfo/title").asText());
            assertEquals("0.7.0", result.at("/agentInfo/version").asText());
            assertTrue(result.at("/agentCapabilities/loadSession").asBoolean());
            assertTrue(result.at("/agentCapabilities/promptCapabilities/embeddedContext").asBoolean());
            assertFalse(result.at("/agentCapabilities/promptCapabilities/image").asBoolean());
            assertFalse(result.at("/agentCapabilities/promptCapabilities/audio").asBoolean());
            assertTrue(result.at("/agentCapabilities/sessionCapabilities/list").isObject());
            assertTrue(result.get("authMethods").isArray());
            assertEquals(0, result.get("authMethods").size());
        }
    }

    @Test
    void promptStreamsChunksToolCallsAndEmbeddedResourceContext(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("hello.txt"), "hello-acp\n", StandardCharsets.UTF_8);
        List<String> receivedUserPrompts = new ArrayList<>();

        LlmClient streamingLlm = new LlmClient() {
            @Override
            public AssistantMessage chat(List<Message> messages, List<AgentTool> tools) {
                if (messages.size() == 2) {
                    receivedUserPrompts.add(((UserMessage) messages.get(1)).message());
                    return new AssistantMessage("先读文件", List.of(
                            new ToolCall("tc-read-1", "read_file", JSON.createObjectNode().put("path", "hello.txt"))),
                            null, Usage.of(30, 10), 5);
                }
                return new AssistantMessage("文件读取完成：hello-acp", List.of(), null, Usage.of(40, 15), 5);
            }

            @Override
            public AssistantMessage stream(List<Message> messages, List<AgentTool> tools, Consumer<String> onText) {
                AssistantMessage reply = chat(messages, tools);
                String text = reply.message();
                if (!text.isEmpty() && onText != null) {
                    onText.accept(text.substring(0, text.length() / 2));
                    onText.accept(text.substring(text.length() / 2));
                }
                return reply;
            }
        };

        try (var h = new TestHarness(tempDir, tempDir.resolve(".sessions"), false, factoryWith(streamingLlm))) {
            h.sendRequest(1, "session/new", JSON.createObjectNode().put("cwd", tempDir.toString()));
            String sessionId = h.readFrame().at("/result/sessionId").asText();
            assertFalse(sessionId.isBlank());

            ArrayNode blocks = JSON.createArrayNode();
            blocks.add(JSON.createObjectNode().put("type", "text").put("text", "检查 hello.txt"));
            ObjectNode resBlock = JSON.createObjectNode().put("type", "resource");
            resBlock.set("resource", JSON.createObjectNode()
                    .put("uri", "file:///ctx/note.md")
                    .put("text", "extra context body"));
            blocks.add(resBlock);

            ObjectNode promptParams = JSON.createObjectNode().put("sessionId", sessionId);
            promptParams.set("prompt", blocks);
            h.sendRequest(2, "session/prompt", promptParams);

            List<String> chunks = new ArrayList<>();
            JsonNode toolCallEvent = null;
            JsonNode toolUpdateEvent = null;
            JsonNode promptResp;

            while (true) {
                JsonNode frame = h.readFrame();
                if ("session/update".equals(frame.path("method").asText(""))) {
                    JsonNode upd = frame.at("/params/update");
                    switch (upd.path("sessionUpdate").asText("")) {
                        case "agent_message_chunk" -> chunks.add(upd.at("/content/text").asText());
                        case "tool_call" -> toolCallEvent = upd;
                        case "tool_call_update" -> toolUpdateEvent = upd;
                        default -> {
                        }
                    }
                } else if (frame.path("id").asInt(-1) == 2) {
                    promptResp = frame;
                    break;
                }
            }

            assertEquals("end_turn", promptResp.at("/result/stopReason").asText());
            assertTrue(chunks.size() >= 4, "两次 LLM 调用均应按分片流式推送 agent_message_chunk");
            assertTrue(String.join("", chunks).contains("文件读取完成：hello-acp"));

            assertNotNull(toolCallEvent);
            assertEquals("tc-read-1", toolCallEvent.get("toolCallId").asText());
            assertEquals("read_file", toolCallEvent.get("name").asText());
            assertEquals("read", toolCallEvent.get("kind").asText());
            assertEquals("pending", toolCallEvent.get("status").asText());
            assertEquals("hello.txt", toolCallEvent.at("/rawInput/path").asText());

            assertNotNull(toolUpdateEvent);
            assertEquals("tc-read-1", toolUpdateEvent.get("toolCallId").asText());
            assertEquals("completed", toolUpdateEvent.get("status").asText());
            assertTrue(toolUpdateEvent.at("/content/0/content/text").asText().contains("hello-acp"));

            assertEquals(1, receivedUserPrompts.size());
            assertTrue(receivedUserPrompts.getFirst().contains("检查 hello.txt"));
            assertTrue(receivedUserPrompts.getFirst().contains("[Embedded Resource: file:///ctx/note.md]"));
            assertTrue(receivedUserPrompts.getFirst().contains("extra context body"));
        }
    }

    @Test
    void bidirectionalPermissionHandlesAllowOnceAllowAlwaysAndFailClosedRejections(@TempDir Path tempDir)
            throws Exception {
        AtomicInteger callSeq = new AtomicInteger();
        LlmClient llm = (messages, tools) -> {
            if (messages.getLast() instanceof ToolResults tr) {
                long okCount = tr.results().stream().filter(r -> !r.error()).count();
                long errCount = tr.results().stream().filter(ToolResult::error).count();
                return new AssistantMessage("results ok=" + okCount + " err=" + errCount);
            }
            return switch (callSeq.incrementAndGet()) {
                case 1 -> new AssistantMessage("", List.of(
                        new ToolCall("w1", "write_file", JSON.createObjectNode().put("path", "once.txt").put("content", "1"))));
                case 2 -> new AssistantMessage("", List.of(
                        new ToolCall("w2", "write_file", JSON.createObjectNode().put("path", "always1.txt").put("content", "2")),
                        new ToolCall("w3", "write_file", JSON.createObjectNode().put("path", "always2.txt").put("content", "3"))));
                case 3 -> new AssistantMessage("", List.of(
                        new ToolCall("s1", "shell", JSON.createObjectNode().put("command", "touch reject.txt")),
                        new ToolCall("s2", "shell", JSON.createObjectNode().put("command", "touch cancel.txt")),
                        new ToolCall("s3", "shell", JSON.createObjectNode().put("command", "touch bogus.txt"))));
                default -> throw new AssertionError("意外调用");
            };
        };

        try (var h = new TestHarness(tempDir, tempDir.resolve(".sessions"), false, factoryWith(llm))) {
            h.sendRequest(1, "session/new", JSON.createObjectNode().put("cwd", tempDir.toString()));
            String sessionId = h.readFrame().at("/result/sessionId").asText();

            // 1) allow_once：允许单次写入 once.txt
            h.sendRequest(2, "session/prompt", JSON.createObjectNode().put("sessionId", sessionId).put("prompt", "写 once.txt"));
            int permCount1 = 0;
            while (true) {
                JsonNode frame = h.readFrame();
                if ("session/request_permission".equals(frame.path("method").asText(""))) {
                    permCount1++;
                    assertEquals("w1", frame.at("/params/toolCall/toolCallId").asText());
                    assertEquals("edit", frame.at("/params/toolCall/kind").asText());
                    assertEquals(3, frame.at("/params/options").size());
                    h.sendPermissionSelected(frame.get("id"), "allow_once");
                } else if (frame.path("id").asInt(-1) == 2) {
                    assertEquals("end_turn", frame.at("/result/stopReason").asText());
                    break;
                }
            }
            assertEquals(1, permCount1);
            assertEquals("1", Files.readString(tempDir.resolve("once.txt")));

            // 2) allow_always：第一次 write_file 触发权限请求并选 allow_always，第二次 write_file 跳过审批直接写入
            h.sendRequest(3, "session/prompt", JSON.createObjectNode().put("sessionId", sessionId).put("prompt", "写两个文件"));
            int permCount2 = 0;
            while (true) {
                JsonNode frame = h.readFrame();
                if ("session/request_permission".equals(frame.path("method").asText(""))) {
                    permCount2++;
                    assertEquals("w2", frame.at("/params/toolCall/toolCallId").asText());
                    h.sendPermissionSelected(frame.get("id"), "allow_always");
                } else if (frame.path("id").asInt(-1) == 3) {
                    assertEquals("end_turn", frame.at("/result/stopReason").asText());
                    break;
                }
            }
            assertEquals(1, permCount2, "allow_always 生效后，本会话第二次同类 write_file 不应重复弹窗审批");
            assertEquals("2", Files.readString(tempDir.resolve("always1.txt")));
            assertEquals("3", Files.readString(tempDir.resolve("always2.txt")));

            // 3) reject_once / cancelled / unknown optionId 全部严格 fail-closed，不执行 shell
            h.sendRequest(4, "session/prompt", JSON.createObjectNode().put("sessionId", sessionId).put("prompt", "尝试三次 shell"));
            int permCount3 = 0;
            List<String> failedStatuses = new ArrayList<>();
            while (true) {
                JsonNode frame = h.readFrame();
                if ("session/request_permission".equals(frame.path("method").asText(""))) {
                    permCount3++;
                    assertEquals("execute", frame.at("/params/toolCall/kind").asText());
                    switch (permCount3) {
                        case 1 -> h.sendPermissionSelected(frame.get("id"), "reject_once");
                        case 2 -> h.sendPermissionCancelled(frame.get("id"));
                        case 3 -> h.sendPermissionSelected(frame.get("id"), "unknown_magic_option");
                        default -> fail("意外权限请求次数：" + permCount3);
                    }
                } else if ("session/update".equals(frame.path("method").asText(""))
                        && "tool_call_update".equals(frame.at("/params/update/sessionUpdate").asText(""))) {
                    failedStatuses.add(frame.at("/params/update/status").asText());
                } else if (frame.path("id").asInt(-1) == 4) {
                    assertEquals("end_turn", frame.at("/result/stopReason").asText());
                    break;
                }
            }
            assertEquals(3, permCount3);
            assertEquals(List.of("failed", "failed", "failed"), failedStatuses);
            assertFalse(Files.exists(tempDir.resolve("reject.txt")));
            assertFalse(Files.exists(tempDir.resolve("cancel.txt")));
            assertFalse(Files.exists(tempDir.resolve("bogus.txt")));
        }
    }

    @Test
    void sessionListAndLoadPersistReplayHistoryAndContinueAcrossFreshServerInstances(@TempDir Path tempDir)
            throws Exception {
        Path sessionDir = tempDir.resolve("shared-sessions");

        LlmClient llm1 = (messages, tools) -> new AssistantMessage("首轮回复：已记住你的名字是 Alice",
                List.of(), null, Usage.of(25, 12), 5);

        String savedSessionId;
        try (var server1 = new TestHarness(tempDir, sessionDir, false, factoryWith(llm1))) {
            server1.sendRequest(1, "session/new", JSON.createObjectNode().put("cwd", tempDir.toString()));
            savedSessionId = server1.readFrame().at("/result/sessionId").asText();

            server1.sendRequest(2, "session/prompt",
                    JSON.createObjectNode().put("sessionId", savedSessionId).put("prompt", "我叫 Alice"));
            while (true) {
                JsonNode frame = server1.readFrame();
                if (frame.path("id").asInt(-1) == 2) {
                    assertEquals("end_turn", frame.at("/result/stopReason").asText());
                    break;
                }
            }
        }

        // 启动全新 AcpServer 实例，验证 session/list、session/load 回放以及带上历史上下文继续对话
        AtomicInteger seenHistorySize = new AtomicInteger();
        LlmClient llm2 = (messages, tools) -> {
            seenHistorySize.set(messages.size());
            boolean remembersAlice = messages.stream()
                    .filter(m -> m instanceof UserMessage)
                    .map(m -> ((UserMessage) m).message())
                    .anyMatch(t -> t.contains("Alice"));
            assertTrue(remembersAlice, "加载后的续聊必须携带历史对话上下文");
            return new AssistantMessage("续聊回复：当然记得，你是 Alice！", List.of(), null, Usage.of(40, 14), 6);
        };

        try (var server2 = new TestHarness(tempDir, sessionDir, false, factoryWith(llm2))) {
            server2.sendRequest(10, "session/list", JSON.createObjectNode());
            JsonNode listResp = server2.readFrame();
            JsonNode sessions = listResp.at("/result/sessions");
            assertEquals(1, sessions.size());
            assertEquals(savedSessionId, sessions.get(0).get("sessionId").asText());
            assertEquals("我叫 Alice", sessions.get(0).get("title").asText());
            assertFalse(sessions.get(0).get("updatedAt").asText().isBlank());

            server2.sendRequest(11, "session/load",
                    JSON.createObjectNode().put("sessionId", savedSessionId).put("cwd", tempDir.toString()));
            List<String> replayed = new ArrayList<>();
            while (true) {
                JsonNode frame = server2.readFrame();
                if ("session/update".equals(frame.path("method").asText(""))) {
                    JsonNode upd = frame.at("/params/update");
                    replayed.add(upd.get("sessionUpdate").asText() + ":" + upd.at("/content/text").asText());
                } else if (frame.path("id").asInt(-1) == 11) {
                    assertEquals(savedSessionId, frame.at("/result/sessionId").asText());
                    break;
                }
            }
            assertEquals(List.of(
                    "user_message_chunk:我叫 Alice",
                    "agent_message_chunk:首轮回复：已记住你的名字是 Alice"), replayed);

            // 在恢复的会话上继续提问
            server2.sendRequest(12, "session/prompt",
                    JSON.createObjectNode().put("sessionId", savedSessionId).put("prompt", "你还记得我叫什么吗？"));
            StringBuilder replyText = new StringBuilder();
            while (true) {
                JsonNode frame = server2.readFrame();
                if ("session/update".equals(frame.path("method").asText(""))) {
                    replyText.append(frame.at("/params/update/content/text").asText());
                } else if (frame.path("id").asInt(-1) == 12) {
                    assertEquals("end_turn", frame.at("/result/stopReason").asText());
                    break;
                }
            }
            assertEquals("续聊回复：当然记得，你是 Alice！", replyText.toString());
            // system + user1 + assistant1 + user2 = 4 条消息
            assertEquals(4, seenHistorySize.get());
        }
    }

    @Test
    void sessionCancelInterruptsInFlightPermissionAndRollsBackSessionState(@TempDir Path tempDir) throws Exception {
        Path sessionDir = tempDir.resolve("cancel-sessions");
        AtomicInteger turn = new AtomicInteger();

        LlmClient llm = (messages, tools) -> switch (turn.incrementAndGet()) {
            case 1 -> new AssistantMessage("第一轮已保存", List.of(), null, Usage.of(20, 8), 5);
            case 2 -> new AssistantMessage("准备写入文件", List.of(
                    new ToolCall("wc-1", "write_file", JSON.createObjectNode()
                            .put("path", "should-not-exist.txt").put("content", "nope"))),
                    null, Usage.of(25, 10), 5);
            default -> throw new AssertionError("被取消的轮次不应进入下一次 LLM 调用");
        };

        try (var h = new TestHarness(tempDir, sessionDir, false, factoryWith(llm))) {
            h.sendRequest(1, "session/new", JSON.createObjectNode().put("cwd", tempDir.toString()));
            String sessionId = h.readFrame().at("/result/sessionId").asText();

            // 先完成一轮正常对话，记录磁盘快照
            h.sendRequest(2, "session/prompt", JSON.createObjectNode().put("sessionId", sessionId).put("prompt", "第一轮"));
            while (true) {
                JsonNode frame = h.readFrame();
                if (frame.path("id").asInt(-1) == 2) {
                    assertEquals("end_turn", frame.at("/result/stopReason").asText());
                    break;
                }
            }
            Path sessionFile = new SessionStore(sessionDir).sessionFile(sessionId);
            String diskSnapshotBeforeCancel = Files.readString(sessionFile, StandardCharsets.UTF_8);

            // 发起第二轮，在收到 session/request_permission 后发送 session/cancel 通知
            h.sendRequest(3, "session/prompt", JSON.createObjectNode().put("sessionId", sessionId).put("prompt", "第二轮待取消"));
            boolean sawPermissionRequest = false;
            JsonNode cancelPromptResp;
            while (true) {
                JsonNode frame = h.readFrame();
                if ("session/request_permission".equals(frame.path("method").asText(""))) {
                    sawPermissionRequest = true;
                    h.sendNotification("session/cancel", JSON.createObjectNode().put("sessionId", sessionId));
                } else if (frame.path("id").asInt(-1) == 3) {
                    cancelPromptResp = frame;
                    break;
                }
            }

            assertTrue(sawPermissionRequest);
            assertEquals("cancelled", cancelPromptResp.at("/result/stopReason").asText());
            assertFalse(Files.exists(tempDir.resolve("should-not-exist.txt")), "被取消的写入不得落地");
            assertEquals(diskSnapshotBeforeCancel, Files.readString(sessionFile, StandardCharsets.UTF_8),
                    "取消后的未提交轮次不得覆写或损坏磁盘会话文件");

            // 验证 session/cancel 作为请求（带 id）也能正常返回 {}
            h.sendRequest(4, "session/cancel", JSON.createObjectNode().put("sessionId", sessionId));
            JsonNode cancelAck = h.readFrame();
            assertEquals(4, cancelAck.get("id").asInt());
            assertTrue(cancelAck.get("result").isObject());
        }
    }

    @Test
    void handlesSessionCloseMaxStepsAndStandardJsonRpcErrors(@TempDir Path tempDir) throws Exception {
        AtomicBoolean closedHookCalled = new AtomicBoolean(false);
        LlmClient loopingLlm = (messages, tools) -> new AssistantMessage("", List.of(
                new ToolCall("loop-1", "runtime_version", JSON.createObjectNode())));

        AcpSessionFactory factory = (sessionId, cwd, clientMcp, approver, store) -> {
            Workspace ws = new Workspace(cwd);
            var pm = new PluginManager(DefaultTools.create(ws), new EventBus(), new HookRegistry());
            var agent = new Agent(loopingLlm, pm, approver, AuditLogger.NOOP,
                    new ContextCompactor(), store, sessionId, "test", "mock", null, 2);
            return new AcpSessionRuntime(agent, ws.root(), new io.github.x03b5.agent.mcp.McpManager());
        };

        try (var h = new TestHarness(tempDir, tempDir.resolve(".sessions"), true, factory)) {
            // 1. 非法 JSON -> -32700 Parse error
            h.sendRaw("{not valid json");
            JsonNode parseErr = h.readFrame();
            assertEquals(-32700, parseErr.at("/error/code").asInt());
            assertTrue(parseErr.get("id").isNull());

            // 2. 未知方法 -> -32601 Method not found
            h.sendRequest(1, "unknown/method", JSON.createObjectNode());
            JsonNode notFoundErr = h.readFrame();
            assertEquals(1, notFoundErr.get("id").asInt());
            assertEquals(-32601, notFoundErr.at("/error/code").asInt());

            // 3. 创建会话并触发 max_turn_requests（maxSteps = 2）
            h.sendRequest(2, "session/new", JSON.createObjectNode().put("cwd", tempDir.toString()));
            String sessionId = h.readFrame().at("/result/sessionId").asText();

            h.sendRequest(3, "session/prompt", JSON.createObjectNode().put("sessionId", sessionId).put("prompt", "一直调用工具"));
            while (true) {
                JsonNode frame = h.readFrame();
                if (frame.path("id").asInt(-1) == 3) {
                    assertEquals("max_turn_requests", frame.at("/result/stopReason").asText());
                    break;
                }
            }

            // 4. session/close 关闭会话后，再向该会话发送 prompt 返回 -32602 Invalid params
            h.sendRequest(4, "session/close", JSON.createObjectNode().put("sessionId", sessionId));
            JsonNode closeResp = h.readFrame();
            assertEquals(4, closeResp.get("id").asInt());
            assertTrue(closeResp.get("result").isObject());
            closedHookCalled.set(true);

            h.sendRequest(5, "session/prompt", JSON.createObjectNode().put("sessionId", sessionId).put("prompt", "已关闭"));
            JsonNode closedPromptErr = h.readFrame();
            assertEquals(5, closedPromptErr.get("id").asInt());
            assertEquals(-32602, closedPromptErr.at("/error/code").asInt());
        }
        assertTrue(closedHookCalled.get());
    }

    @Test
    void parsesAcpCliFlagAlongWithStage6Flags() {
        AgentContext.CliOptions parsed = AgentContext.parseArgs(new String[]{
                "--acp", "--local", "chat",
                "--workspace", "/tmp",
                "--auto-approve",
                "--trace-events",
                "--max-concurrency", "4"
        });
        assertTrue(parsed.acp());
        assertTrue(parsed.local());
        assertTrue(parsed.autoApprove());
        assertTrue(parsed.traceEvents());
        assertEquals(Path.of("/tmp"), parsed.workspacePath());
        assertEquals(4, parsed.maxConcurrency());
        assertEquals(List.of("chat"), parsed.positional());

        assertFalse(AgentContext.parseArgs(new String[]{"--local"}).acp());
    }
}
