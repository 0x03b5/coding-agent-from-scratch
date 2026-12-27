package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.RuntimeVersionTool;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用本机回环 HttpServer 对官方 OpenAI 与 Anthropic Java SDK 进行端到端集成测试（无需外部 API Key）。
 */
class SdkClientsIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void openAiChatNonStreamingAndStreamingWithToolCallsAndUsage() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonNode req = JSON.readTree(exchange.getRequestBody());
            requests.add(req);
            boolean stream = req.path("stream").asBoolean(false);
            if (!stream) {
                String reply = requests.size() == 1 ? """
                        {
                          "id": "chatcmpl-1",
                          "object": "chat.completion",
                          "created": 1700000000,
                          "model": "test-model",
                          "choices": [{
                            "index": 0,
                            "finish_reason": "tool_calls",
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "call_1",
                                "type": "function",
                                "function": {"name": "runtime_version", "arguments": "{}"}
                              }]
                            }
                          }],
                          "usage": {"prompt_tokens": 20, "completion_tokens": 10, "total_tokens": 30}
                        }
                        """ : """
                        {
                          "id": "chatcmpl-2",
                          "object": "chat.completion",
                          "created": 1700000001,
                          "model": "test-model",
                          "choices": [{
                            "index": 0,
                            "finish_reason": "stop",
                            "message": {"role": "assistant", "content": "非流式完成"}
                          }],
                          "usage": {"prompt_tokens": 40, "completion_tokens": 15, "total_tokens": 55}
                        }
                        """;
                writeJson(exchange, 200, reply);
            } else {
                String sse = """
                        data: {"id":"chatcmpl-s1","object":"chat.completion.chunk","created":1700000002,"model":"test-model","choices":[{"index":0,"delta":{"role":"assistant","content":"你好"},"finish_reason":null}]}

                        data: {"id":"chatcmpl-s1","object":"chat.completion.chunk","created":1700000002,"model":"test-model","choices":[{"index":0,"delta":{"content":"世界"},"finish_reason":"stop"}]}

                        data: {"id":"chatcmpl-s1","object":"chat.completion.chunk","created":1700000002,"model":"test-model","choices":[],"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}

                        data: [DONE]

                        """;
                writeSse(exchange, sse);
            }
        });
        server.start();
        try {
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var client = new OpenAiChatClient(baseUrl, "test-key", "test-model", Duration.ofSeconds(10), 0);
            var agent = new Agent(client, List.of(new RuntimeVersionTool()));

            List<Message> history = agent.send("查版本");
            assertEquals("非流式完成", ((AssistantMessage) history.getLast()).message());
            assertEquals(2, requests.size());
            assertEquals("runtime_version", requests.get(0).at("/tools/0/function/name").asText());
            assertEquals(Runtime.version().toString(), requests.get(1).at("/messages/3/content").asText());
            assertEquals(new SessionUsage(2, 60, 25, 85, agent.usage().totalLatencyMs()), agent.usage());

            var chunks = new ArrayList<String>();
            List<Message> afterStream = agent.send("流式问候", chunks::add);
            assertEquals(List.of("你好", "世界"), chunks);
            AssistantMessage streamed = (AssistantMessage) afterStream.getLast();
            assertEquals("你好世界", streamed.message());
            assertEquals(new Usage(12, 8, 20), streamed.usage());
            assertTrue(requests.get(2).at("/stream_options/include_usage").asBoolean());
            assertEquals(3, agent.usage().requests());
            assertEquals(105, agent.usage().totalTokens());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void openAiResponsesNonStreamingAndStreamingWithToolCallsAndUsage() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            JsonNode req = JSON.readTree(exchange.getRequestBody());
            requests.add(req);
            boolean stream = req.path("stream").asBoolean(false);
            if (!stream) {
                String reply = requests.size() == 1 ? """
                        {
                          "id": "resp_1",
                          "object": "response",
                          "created_at": 1700000000,
                          "status": "completed",
                          "model": "test-model",
                          "output": [{
                            "type": "function_call",
                            "id": "fc_item_1",
                            "call_id": "call_r1",
                            "name": "runtime_version",
                            "arguments": "{}"
                          }],
                          "usage": {"input_tokens": 15, "output_tokens": 7, "total_tokens": 22}
                        }
                        """ : """
                        {
                          "id": "resp_2",
                          "object": "response",
                          "created_at": 1700000001,
                          "status": "completed",
                          "model": "test-model",
                          "output": [{
                            "type": "message",
                            "id": "msg_2",
                            "status": "completed",
                            "role": "assistant",
                            "content": [{"type": "output_text", "text": "Responses 完成", "annotations": []}]
                          }],
                          "usage": {"input_tokens": 30, "output_tokens": 9, "total_tokens": 39}
                        }
                        """;
                writeJson(exchange, 200, reply);
            } else {
                String sse = """
                        event: response.output_text.delta
                        data: {"type":"response.output_text.delta","sequence_number":1,"item_id":"msg_3","output_index":0,"content_index":0,"delta":"流式"}

                        event: response.output_text.delta
                        data: {"type":"response.output_text.delta","sequence_number":2,"item_id":"msg_3","output_index":0,"content_index":0,"delta":"响应"}

                        event: response.completed
                        data: {"type":"response.completed","sequence_number":3,"response":{"id":"resp_3","object":"response","created_at":1700000002,"status":"completed","model":"test-model","output":[{"type":"message","id":"msg_3","status":"completed","role":"assistant","content":[{"type":"output_text","text":"流式响应","annotations":[]}]}],"usage":{"input_tokens":18,"output_tokens":6,"total_tokens":24}}}

                        """;
                writeSse(exchange, sse);
            }
        });
        server.start();
        try {
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var client = new OpenAiResponsesClient(baseUrl, null, "test-model", Duration.ofSeconds(10), 0);
            var agent = new Agent(client, List.of(new RuntimeVersionTool()));

            List<Message> history = agent.send("查版本");
            assertEquals("Responses 完成", ((AssistantMessage) history.getLast()).message());
            assertEquals(2, requests.size());
            assertEquals("call_r1", requests.get(1).at("/input/2/call_id").asText());
            assertEquals("function_call_output", requests.get(1).at("/input/2/type").asText());
            assertEquals(Runtime.version().toString(), requests.get(1).at("/input/2/output").asText());

            var chunks = new ArrayList<String>();
            List<Message> afterStream = agent.send("再来一次", chunks::add);
            assertEquals(List.of("流式", "响应"), chunks);
            assertEquals("流式响应", ((AssistantMessage) afterStream.getLast()).message());
            assertEquals(new Usage(18, 6, 24), ((AssistantMessage) afterStream.getLast()).usage());
            assertEquals(85, agent.usage().totalTokens());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anthropicNonStreamingAndStreamingWithToolCallsAndUsage() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            JsonNode req = JSON.readTree(exchange.getRequestBody());
            requests.add(req);
            boolean stream = req.path("stream").asBoolean(false);
            if (!stream) {
                String reply = requests.size() == 1 ? """
                        {
                          "id": "msg_1",
                          "type": "message",
                          "role": "assistant",
                          "model": "claude-test",
                          "stop_reason": "tool_use",
                          "content": [
                            {"type": "text", "text": "我来查询"},
                            {"type": "tool_use", "id": "tu_1", "name": "runtime_version", "input": {}},
                            {"type": "tool_use", "id": "tu_2", "name": "missing_tool", "input": {}}
                          ],
                          "usage": {"input_tokens": 25, "output_tokens": 14}
                        }
                        """ : """
                        {
                          "id": "msg_2",
                          "type": "message",
                          "role": "assistant",
                          "model": "claude-test",
                          "stop_reason": "end_turn",
                          "content": [{"type": "text", "text": "Anthropic 完成"}],
                          "usage": {"input_tokens": 50, "output_tokens": 11}
                        }
                        """;
                writeJson(exchange, 200, reply);
            } else {
                String sse = """
                        event: message_start
                        data: {"type":"message_start","message":{"id":"msg_s1","type":"message","role":"assistant","model":"claude-test","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":16,"output_tokens":1}}}

                        event: content_block_start
                        data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"流式"}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Claude"}}

                        event: content_block_stop
                        data: {"type":"content_block_stop","index":0}

                        event: message_delta
                        data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":9}}

                        event: message_stop
                        data: {"type":"message_stop"}

                        """;
                writeSse(exchange, sse);
            }
        });
        server.start();
        try {
            // 传入带 /v1/messages 的地址，验证 normalizeBaseUrl 能正确去重不拼出 /v1/messages/v1/messages
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages");
            var client = new AnthropicClient(endpoint, "fake-key", "claude-test", Duration.ofSeconds(10), 0);
            var agent = new Agent(client, List.of(new RuntimeVersionTool()));

            List<Message> history = agent.send("查版本");
            assertEquals("Anthropic 完成", ((AssistantMessage) history.getLast()).message());
            assertEquals(2, requests.size());
            assertEquals("runtime_version", requests.get(0).at("/tools/0/name").asText());
            assertEquals("tu_1", requests.get(1).at("/messages/2/content/0/tool_use_id").asText());
            assertEquals(Runtime.version().toString(), requests.get(1).at("/messages/2/content/0/content").asText());
            assertTrue(requests.get(1).at("/messages/2/content/1/is_error").asBoolean());

            var chunks = new ArrayList<String>();
            List<Message> afterStream = agent.send("流式回复", chunks::add);
            assertEquals(List.of("流式", "Claude"), chunks);
            AssistantMessage streamed = (AssistantMessage) afterStream.getLast();
            assertEquals("流式Claude", streamed.message());
            assertEquals(new Usage(16, 9, 25), streamed.usage());
            assertEquals(125, agent.usage().totalTokens());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void translatesUnauthorizedErrorsCleanlyForBothSdks() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange ->
                writeJson(exchange, 401, """
                        {"error":{"message":"invalid api key","type":"invalid_request_error"}}
                        """));
        server.createContext("/v1/messages", exchange ->
                writeJson(exchange, 401, """
                        {"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}
                        """));
        server.start();
        try {
            int port = server.getAddress().getPort();
            var openAi = new OpenAiChatClient(
                    URI.create("http://127.0.0.1:" + port + "/v1"), "bad", "m", Duration.ofSeconds(5), 0);
            IOException openAiErr = assertThrows(IOException.class,
                    () -> openAi.chat(List.of(new UserMessage("hi")), List.of()));
            assertTrue(openAiErr.getMessage().contains("401"), openAiErr.getMessage());

            var anthropic = new AnthropicClient(
                    URI.create("http://127.0.0.1:" + port), "bad", "m", Duration.ofSeconds(5), 0);
            IOException anthropicErr = assertThrows(IOException.class,
                    () -> anthropic.chat(List.of(new UserMessage("hi")), List.of()));
            assertTrue(anthropicErr.getMessage().contains("401"), anthropicErr.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void localClientConnectsAllThreeProtocolsWithV1BaseUrlAndIsolatedApiKey() throws Exception {
        var authHeaders = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            authHeaders.add("chat:" + exchange.getRequestHeaders().getFirst("Authorization"));
            writeJson(exchange, 200, """
                    {
                      "id": "chatcmpl-local",
                      "object": "chat.completion",
                      "created": 1700000000,
                      "model": "qwen2.5:14b",
                      "choices": [{
                        "index": 0,
                        "finish_reason": "stop",
                        "message": {"role": "assistant", "content": "chat-ok"}
                      }]
                    }
                    """);
        });
        server.createContext("/v1/responses", exchange -> {
            authHeaders.add("responses:" + exchange.getRequestHeaders().getFirst("Authorization"));
            writeJson(exchange, 200, """
                    {
                      "id": "resp-local",
                      "object": "response",
                      "created_at": 1700000000,
                      "status": "completed",
                      "model": "qwen2.5:14b",
                      "output": [{
                        "type": "message",
                        "id": "msg-local",
                        "status": "completed",
                        "role": "assistant",
                        "content": [{"type": "output_text", "text": "responses-ok", "annotations": []}]
                      }]
                    }
                    """);
        });
        server.createContext("/v1/messages", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String xApiKey = exchange.getRequestHeaders().getFirst("x-api-key");
            authHeaders.add("anthropic:" + (xApiKey != null ? xApiKey : auth));
            writeJson(exchange, 200, """
                    {
                      "id": "msg-local",
                      "type": "message",
                      "role": "assistant",
                      "model": "qwen2.5:14b",
                      "stop_reason": "end_turn",
                      "content": [{"type": "text", "text": "anthropic-ok"}],
                      "usage": {"input_tokens": 5, "output_tokens": 3}
                    }
                    """);
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var config = AgentContext.resolveLocalConfig(baseUrl, "qwen2.5:14b", java.util.Map.of(
                    "OPENAI_API_KEY", "sk-must-not-leak",
                    "ANTHROPIC_API_KEY", "sk-ant-must-not-leak"
            ));

            var chatReply = AgentContext.localClient("chat", config, Duration.ofSeconds(5), 0)
                    .chat(List.of(new UserMessage("hi")), List.of());
            var responsesReply = AgentContext.localClient("responses", config, Duration.ofSeconds(5), 0)
                    .chat(List.of(new UserMessage("hi")), List.of());
            var anthropicReply = AgentContext.localClient("anthropic", config, Duration.ofSeconds(5), 0)
                    .chat(List.of(new UserMessage("hi")), List.of());

            assertEquals("chat-ok", chatReply.message());
            assertEquals("responses-ok", responsesReply.message());
            assertEquals("anthropic-ok", anthropicReply.message());
            assertEquals(List.of("chat:Bearer local", "responses:Bearer local", "anthropic:Bearer local"), authHeaders);
        } finally {
            server.stop(0);
        }
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void writeSse(com.sun.net.httpserver.HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
