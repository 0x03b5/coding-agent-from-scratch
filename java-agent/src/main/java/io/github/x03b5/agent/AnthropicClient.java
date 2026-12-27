package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.AssistantMessage;
import io.github.x03b5.agent.dto.AnthropicMessages.Event;
import io.github.x03b5.agent.dto.AnthropicMessages.Request;
import io.github.x03b5.agent.dto.AnthropicMessages.Response;
import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.function.Consumer;

/** Anthropic Messages 使用独立的版本和认证请求头。 */
public final class AnthropicClient extends HttpLlmClient<Request, Response> {
    /**
     * 使用默认重试策略（最多重试 5 次）创建客户端。
     * @param endpoint 完整请求地址
     * @param apiKey 访问凭据，本地免认证服务可传 null
     * @param model 模型名称
     */
    public AnthropicClient(URI endpoint, String apiKey, String model) {
        this(endpoint, apiKey, model, RetryPolicy.DEFAULT);
    }

    /**
     * 使用自定义重试策略创建客户端。
     * @param endpoint 完整请求地址
     * @param apiKey 访问凭据，本地免认证服务可传 null
     * @param model 模型名称
     * @param retryPolicy HTTP 请求重试策略
     */
    public AnthropicClient(URI endpoint, String apiKey, String model, RetryPolicy retryPolicy) {
        super(endpoint, apiKey, model, Response.class, retryPolicy);
    }

    @Override
    void headers(okhttp3.Request.Builder request, String key) {
        request.header("anthropic-version", "2023-06-01");
        if (key != null && !key.isBlank()) request.header("x-api-key", key);
    }

    @Override
    Request buildRequest(List<Message> messages, List<AgentTool> tools, boolean stream) {
        return Request.from(model, messages, tools, stream);
    }

    @Override
    AssistantMessage readReply(Response response) throws IOException {
        return response.toAssistantMessage();
    }

    @Override
    AssistantMessage readStream(SseReader events, Consumer<String> onText) throws IOException {
        return events.read(Event.class, new AnthropicStreamAccumulator(onText));
    }
}
