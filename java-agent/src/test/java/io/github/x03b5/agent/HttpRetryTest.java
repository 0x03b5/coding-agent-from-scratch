package io.github.x03b5.agent;

import com.sun.net.httpserver.HttpServer;
import io.github.x03b5.agent.Message.AssistantMessage;
import io.github.x03b5.agent.Message.UserMessage;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 验证模型 HTTP 请求的 5 次重试、不重试边界和流式输出安全保护。 */
class HttpRetryTest {
    private static final RetryPolicy FAST_FIVE = new RetryPolicy(5, Duration.ZERO, Duration.ZERO);

    @Test
    void retriesUpToFiveTimesOnTransientStatusesAndSucceedsOnSixthAttempt() throws Exception {
        int[] codes = {503, 429, 500, 502, 529, 200};
        var attempts = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int code = codes[Math.min(attempts.getAndIncrement(), codes.length - 1)];
            if (code == 429) exchange.getResponseHeaders().add("Retry-After", "0");
            if (code != 200) {
                exchange.sendResponseHeaders(code, -1);
                exchange.close();
                return;
            }
            byte[] body = """
                    {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"成功"}}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            var url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            var client = new OpenAiChatClient(url, null, "model", FAST_FIVE);
            AssistantMessage reply = client.chat(List.of(new UserMessage("hi")), List.of());
            assertEquals("成功", reply.message());
            assertEquals(6, attempts.get()); // 首次请求 + 5 次重试
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stopsAfterFiveRetriesWhenServerKeepsFailing() throws Exception {
        var attempts = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            exchange.getRequestBody().readAllBytes();
            attempts.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        try {
            var url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages");
            var client = new AnthropicClient(url, "fake", "model", FAST_FIVE);
            IOException error = assertThrows(IOException.class,
                    () -> client.chat(List.of(new UserMessage("hi")), List.of()));
            assertTrue(error.getMessage().contains("503"));
            assertEquals(6, attempts.get()); // 首次请求 + 5 次重试
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failsFastWithoutRetryOnNonRetryableClientErrors() throws Exception {
        for (int status : List.of(400, 401, 403, 404)) {
            var attempts = new AtomicInteger();
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/responses", exchange -> {
                exchange.getRequestBody().readAllBytes();
                attempts.incrementAndGet();
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
            });
            server.start();
            try {
                var url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses");
                var client = new OpenAiResponsesClient(url, "bad-key", "model", FAST_FIVE);
                IOException error = assertThrows(IOException.class,
                        () -> client.chat(List.of(new UserMessage("hi")), List.of()));
                assertTrue(error.getMessage().contains(String.valueOf(status)));
                assertEquals(1, attempts.get(), "HTTP " + status + " 不应重试");
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void retriesStreamFailureBeforeTextEmittedButNotAfter() throws Exception {
        var attempts = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/retry-before-text", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int n = attempts.incrementAndGet();
            if (n == 1) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                if (n == 2) return; // 未发送任何可见文本就断流，可安全重试
                out.write("""
                        data: {"choices":[{"delta":{"content":"恢复成功"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """.getBytes(StandardCharsets.UTF_8));
            }
        });
        var partialAttempts = new AtomicInteger();
        server.createContext("/fail-after-text", exchange -> {
            exchange.getRequestBody().readAllBytes();
            partialAttempts.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"半截\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var recoverable = new OpenAiChatClient(
                    URI.create("http://127.0.0.1:" + port + "/retry-before-text"), null, "model", FAST_FIVE);
            var pieces = new ArrayList<String>();
            AssistantMessage reply = recoverable.stream(List.of(new UserMessage("hi")), List.of(), pieces::add);
            assertEquals("恢复成功", reply.message());
            assertEquals(List.of("恢复成功"), pieces);
            assertEquals(3, attempts.get());

            var unrecoverable = new OpenAiChatClient(
                    URI.create("http://127.0.0.1:" + port + "/fail-after-text"), null, "model", FAST_FIVE);
            var partial = new ArrayList<String>();
            assertThrows(IOException.class,
                    () -> unrecoverable.stream(List.of(new UserMessage("hi")), List.of(), partial::add));
            assertEquals(List.of("半截"), partial);
            assertEquals(1, partialAttempts.get(), "已向回调输出部分文本后不能重试");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void defaultPolicyHasFiveRetriesAndRespectsRetryAfterAndCap() {
        assertEquals(5, RetryPolicy.DEFAULT.maxRetries());
        Duration d1 = RetryPolicy.DEFAULT.delayFor(1, null);
        assertTrue(d1.toMillis() >= 375 && d1.toMillis() <= 500, "首次退避应在 375~500ms：" + d1);
        Duration d5 = RetryPolicy.DEFAULT.delayFor(5, null);
        assertTrue(d5.toMillis() >= 6000 && d5.toMillis() <= 8000, "第 5 次退避应在 6~8s：" + d5);
        assertEquals(Duration.ofSeconds(3), RetryPolicy.DEFAULT.delayFor(1, Duration.ofSeconds(3)));
        assertEquals(Duration.ofSeconds(16), RetryPolicy.DEFAULT.delayFor(1, Duration.ofSeconds(120)));

        assertEquals(Duration.ofSeconds(7), HttpLlmClient.parseRetryAfter("7"));
        assertNull(HttpLlmClient.parseRetryAfter("invalid"));
        String futureDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now().plusSeconds(5));
        Duration parsed = HttpLlmClient.parseRetryAfter(futureDate);
        assertNotNull(parsed);
        assertTrue(parsed.toSeconds() >= 2 && parsed.toSeconds() <= 6, "解析日期头偏差过大：" + parsed);
    }
}
