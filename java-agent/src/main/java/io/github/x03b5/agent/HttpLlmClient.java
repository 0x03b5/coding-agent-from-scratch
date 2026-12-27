package io.github.x03b5.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.x03b5.agent.Message.AssistantMessage;
import io.github.x03b5.agent.tools.AgentTool;
import okhttp3.*;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 三种协议共用连接、超时和响应生命周期。
 * @param <Req> 可直接序列化的协议请求
 * @param <Res> 非流式响应，SSE 使用各自的 StreamEvent 实现
 */
abstract class HttpLlmClient<Req, Res> implements LlmClient {
    static final ObjectMapper JSON = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.MINUTES).followRedirects(false).retryOnConnectionFailure(false).build();
    private final Class<Res> responseType;
    private final URI endpoint;
    private final String apiKey;
    private final RetryPolicy retryPolicy;
    final String model;

    HttpLlmClient(URI endpoint, String apiKey, String model, Class<Res> responseType) {
        this(endpoint, apiKey, model, responseType, RetryPolicy.DEFAULT);
    }

    HttpLlmClient(URI endpoint, String apiKey, String model, Class<Res> responseType, RetryPolicy retryPolicy) {
        this.responseType = responseType;
        if (model == null || model.isBlank()) throw new IllegalArgumentException("请配置模型名称");
        this.endpoint = endpoint;
        this.apiKey = apiKey;
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy 不能为空");
        this.model = model;
    }

    abstract Req buildRequest(List<Message> messages, List<AgentTool> tools, boolean stream);
    abstract AssistantMessage readReply(Res response) throws IOException;
    abstract AssistantMessage readStream(SseReader events, Consumer<String> onText) throws IOException;

    void headers(Request.Builder request, String key) {
        if (key != null && !key.isBlank()) request.header("Authorization", "Bearer " + key);
    }

    @Override
    public AssistantMessage chat(List<Message> messages, List<AgentTool> tools)
            throws IOException, InterruptedException {
        return request(messages, tools, null);
    }

    @Override
    public AssistantMessage stream(List<Message> messages, List<AgentTool> tools, Consumer<String> onText)
            throws IOException, InterruptedException {
        return request(messages, tools, onText);
    }

    private AssistantMessage request(List<Message> messages, List<AgentTool> tools, Consumer<String> onText)
            throws IOException, InterruptedException {
        Req payload = buildRequest(messages, tools, onText != null);
        var builder = new Request.Builder().url(endpoint.toString())
                .header("Accept", onText == null ? "application/json" : "text/event-stream")
                .post(RequestBody.create(JSON.writeValueAsBytes(payload), JSON_TYPE));
        headers(builder, apiKey);
        Request httpRequest = builder.build();

        for (int retry = 0; ; retry++) {
            try {
                return executeOnce(httpRequest, onText);
            } catch (RetryableException e) {
                if (retry >= retryPolicy.maxRetries()) throw e.cause;
                Duration delay = retryPolicy.delayFor(retry + 1, e.retryAfter);
                if (!delay.isZero()) Thread.sleep(delay);
            }
        }
    }

    private AssistantMessage executeOnce(Request httpRequest, Consumer<String> onText)
            throws IOException, RetryableException {
        Response response;
        try {
            response = HTTP.newCall(httpRequest).execute();
        } catch (IOException e) {
            // 连接失败、读写超时等底层网络异常可重试。
            throw new RetryableException(e, null);
        }
        try (response) {
            if (!response.isSuccessful()) {
                int code = response.code();
                var error = new IOException("模型请求失败，HTTP " + code);
                if (isRetryableStatus(code)) {
                    throw new RetryableException(error, parseRetryAfter(response.header("Retry-After")));
                }
                throw error;
            }
            ResponseBody body = response.body();
            if (onText == null) {
                byte[] raw;
                try {
                    raw = body.bytes();
                } catch (IOException e) {
                    throw new RetryableException(e, null);
                }
                Res reply = JSON.readValue(raw, responseType);
                if (reply == null) throw new IOException("模型返回空响应");
                return readReply(reply);
            }
            boolean[] emitted = {false};
            Consumer<String> tracked = delta -> {
                emitted[0] = true;
                onText.accept(delta);
            };
            try {
                return readStream(new SseReader(body.charStream()), tracked);
            } catch (IOException e) {
                // 尚未向用户输出任何可见文字前的传输中断可安全重试；已输出部分文字则不能重复拼接。
                if (!emitted[0] && isRetryableStreamError(e)) {
                    throw new RetryableException(e, null);
                }
                throw e;
            }
        }
    }

    /** 408 超时、429 限流、5xx（含 Anthropic 529 过载）属于临时错误；400/401/403/404 直接失败。 */
    private static boolean isRetryableStatus(int code) {
        return code == 408 || code == 429 || code >= 500;
    }

    private static boolean isRetryableStreamError(IOException e) {
        return e instanceof EOFException || e instanceof SocketException || e instanceof InterruptedIOException;
    }

    /** 解析 HTTP Retry-After 头，兼容整数秒和 RFC 1123 日期格式。 */
    static Duration parseRetryAfter(String header) {
        if (header == null || header.isBlank()) return null;
        String value = header.strip();
        try {
            long seconds = Long.parseLong(value);
            return seconds < 0 ? null : Duration.ofSeconds(seconds);
        } catch (NumberFormatException ignored) {
            // 继续尝试 HTTP 日期格式
        }
        try {
            Instant target = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration diff = Duration.between(Instant.now(), target);
            return diff.isNegative() ? Duration.ZERO : diff;
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static final class RetryableException extends Exception {
        final IOException cause;
        final Duration retryAfter;

        RetryableException(IOException cause, Duration retryAfter) {
            super(cause);
            this.cause = cause;
            this.retryAfter = retryAfter;
        }
    }
}
