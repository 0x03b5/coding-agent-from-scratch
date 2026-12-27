package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.x03b5.agent.tools.CommandTool;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class AnthropicClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void sendsAssistantCallsAndMatchingResultsTogether() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var apiKeyHeaders = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            String key = exchange.getRequestHeaders().getFirst("x-api-key");
            if (key != null) apiKeyHeaders.add(key);
            requests.add(JSON.readTree(exchange.getRequestBody()));
            String reply = requests.size() == 1 ? """
                    {"stop_reason":"tool_use","content":[
                      {"type":"text","text":"我来查询"},
                      {"type":"tool_use","id":"a","name":"command","input":{"command":"java_version"}},
                      {"type":"tool_use","id":"b","name":"unknown","input":{}}
                    ]}
                    """ : """
                    {"stop_reason":"end_turn","content":[{"type":"text","text":"完成"}]}
                    """;
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages");
            var agent = new Agent(new AnthropicClient(endpoint, "fake-key", "test-model"), List.of(new CommandTool()));
            List<Message> history = agent.send("查版本");

            assertEquals(new Message.AssistantMessage("完成"), history.get(4));
            assertEquals(2, requests.size());
            assertEquals(List.of("fake-key", "fake-key"), apiKeyHeaders);
            assertEquals("command", requests.get(0).at("/tools/0/name").asText());
            assertTrue(requests.get(0).hasNonNull("system"));

            var messages = requests.get(1).get("messages");
            assertEquals(3, messages.size());
            assertEquals("查版本", messages.at("/0/content").asText());
            assertEquals("assistant", messages.at("/1/role").asText());
            assertEquals("a", messages.at("/1/content/1/id").asText());
            assertEquals("user", messages.at("/2/role").asText());
            assertEquals("a", messages.at("/2/content/0/tool_use_id").asText());
            assertEquals(Runtime.version().toString(), messages.at("/2/content/0/content").asText());
            assertFalse(messages.at("/2/content/0/is_error").asBoolean());
            assertEquals("b", messages.at("/2/content/1/tool_use_id").asText());
            assertTrue(messages.at("/2/content/1/is_error").asBoolean());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void incompleteMaxTokensResponseIsRejected() throws Exception {
        var client = new AnthropicClient(URI.create("http://127.0.0.1/"), null, "test");
        JsonNode partial = JSON.readTree("""
                {"stop_reason":"max_tokens","content":[{"type":"text","text":"未完成"}]}
                """);
        assertThrows(IOException.class, () -> client.parseResponse(partial));
    }
}
