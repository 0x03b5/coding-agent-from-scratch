package io.github.x03b5.agent;

import com.sun.net.httpserver.HttpServer;
import io.github.x03b5.agent.Message.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class StreamTest {
    private static final URI ENDPOINT = URI.create("http://127.0.0.1/");

    private static SseReader events(String data) {
        return new SseReader(new StringReader(data));
    }

    @Test
    void firstCallbackArrivesBeforeHttpEofAndFailedTurnIsNotCommitted() throws Exception {
        var received = new CountDownLatch(1);
        var index = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var request = HttpLlmClient.JSON.readTree(exchange.getRequestBody());
            int n = index.incrementAndGet();
            if (!request.path("stream").asBoolean() || request.path("messages").size() != (n == 1 ? 2 : 4)
                    || !"Bearer test".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(400, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                // 第二轮故意断线。第三轮请求应只含第一轮的历史和本次问题。
                if (n == 2 || !received.await(3, TimeUnit.SECONDS)) return;
                out.write("""
                        data: {"choices":[{"delta":{"content":"好"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """.getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            var url = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var agent = new Agent(new OpenAiChatClient(url, "test", "model"), List.of());
            var pieces = new ArrayList<String>();
            agent.send("第一轮", s -> { pieces.add(s); received.countDown(); });
            assertEquals(List.of("你", "好"), pieces);
            assertThrows(IOException.class, () -> agent.send("中断", pieces::add));
            assertEquals(5, agent.send("重试", pieces::add).size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void assemblesTwoInterleavedChatCallsByIndex() throws IOException {
        var client = new OpenAiChatClient(ENDPOINT, null, "model");
        var reply = client.readStream(events("""
                : keep-alive

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"one","arguments":"{"}},{"index":1,"id":"b","function":{"name":"two","arguments":"{"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\\"x\\":2}"}},{"index":0,"function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """), s -> fail("工具参数不应输出"));
        assertEquals("a", reply.toolCalls().get(0).id());
        assertEquals(2, reply.toolCalls().get(1).input().get("x").asInt());
    }

    @Test
    void responsesUsesCallIdAndDoesNotPrintCompletedTextTwice() throws IOException {
        var client = new OpenAiResponsesClient(ENDPOINT, null, "model");
        var pieces = new ArrayList<String>();
        var reply = client.readStream(events("""
                data: {"type":"response.output_text.delta","delta":"开始"}

                data: {"type":"response.completed","response":{"status":"completed","output":[
                data: {"type":"message","role":"assistant","content":[{"type":"output_text","text":"开始"}]},
                data: {"type":"function_call","id":"item","call_id":"call","name":"one","arguments":"{}"}]}}

                """), pieces::add);
        assertEquals(List.of("开始"), pieces);
        var result = new ToolResults(List.of(new ToolResult(reply.toolCalls().get(0).id(), "ok", false)));
        var request = client.buildRequest(List.of(reply, result), List.of(), true);
        var body = HttpLlmClient.JSON.valueToTree(request);
        assertEquals("call", body.at("/input/2/call_id").asText());
        assertEquals("function_call_output", body.at("/input/2/type").asText());
    }

    @Test
    void anthropicToolInputIsNotExecutedBeforeMessageStop() throws IOException {
        var client = new AnthropicClient(ENDPOINT, null, "model");
        String stream = """
                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"a","name":"one","input":{}}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\\"x\\":"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"123}"}}

                data: {"type":"content_block_stop","index":0}

                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"}}

                """;
        assertThrows(IOException.class, () -> client.readStream(events(stream), s -> fail()));
        var reply = client.readStream(events(stream + "data: {\"type\":\"message_stop\"}\n\n"), s -> fail());
        assertEquals(123, reply.toolCalls().get(0).input().get("x").asInt());
    }

    @Test
    void rejectedOrIncompleteEventsFail() {
        var client = new OpenAiResponsesClient(ENDPOINT, null, "model");
        for (String type : List.of("error", "response.incomplete", "response.failed")) {
            var stream = events("data: {\"type\":\"" + type + "\"}\r\n\r\n");
            assertThrows(IOException.class, () -> client.readStream(stream, s -> fail()));
        }
    }
}
