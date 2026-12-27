package io.github.x03b5.agent;

import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;

/**
 * 统一封装官方 SDK 的公共配置、默认参数与异常分类转换。
 */
final class SdkSupport {
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);
    static final int DEFAULT_MAX_RETRIES = 3;
    static final String LOCAL_DUMMY_API_KEY = "local";
    static final ObjectMapper JSON = new ObjectMapper()
            .setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL);

    private SdkSupport() {
    }

    static String effectiveApiKey(String apiKey) {
        return (apiKey == null || apiKey.isBlank()) ? LOCAL_DUMMY_API_KEY : apiKey;
    }

    static Duration validTimeout(Duration timeout) {
        if (timeout == null) {
            return DEFAULT_TIMEOUT;
        }
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout 必须大于 0");
        }
        return timeout;
    }

    static int validMaxRetries(int maxRetries) {
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries 不能小于 0");
        }
        return maxRetries;
    }

    static String requireModel(String model) {
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("请配置模型名称");
        }
        return model;
    }

    static IOException translateOpenAiError(OpenAIException e) {
        if (e instanceof com.openai.errors.UnauthorizedException || e instanceof com.openai.errors.PermissionDeniedException) {
            int code = ((OpenAIServiceException) e).statusCode();
            return new IOException("OpenAI 认证或权限失败（HTTP " + code + "），请检查 API Key：" + e.getMessage(), e);
        }
        if (e instanceof com.openai.errors.RateLimitException) {
            return new IOException("OpenAI 触发限流（HTTP 429），已耗尽重试，请稍后再试：" + e.getMessage(), e);
        }
        if (e instanceof OpenAIServiceException se) {
            return new IOException("OpenAI 服务端错误（HTTP " + se.statusCode() + "）：" + se.getMessage(), e);
        }
        if (e instanceof OpenAIIoException) {
            if (isTimeout(e)) {
                return new IOException("OpenAI 请求超时：" + e.getMessage(), e);
            }
            return new IOException("OpenAI 网络或流式传输异常：" + e.getMessage(), e);
        }
        return new IOException("OpenAI SDK 调用失败：" + e.getMessage(), e);
    }

    static IOException translateAnthropicError(AnthropicException e) {
        if (e instanceof com.anthropic.errors.UnauthorizedException
                || e instanceof com.anthropic.errors.PermissionDeniedException) {
            int code = ((AnthropicServiceException) e).statusCode();
            return new IOException("Anthropic 认证或权限失败（HTTP " + code + "），请检查 API Key：" + e.getMessage(), e);
        }
        if (e instanceof com.anthropic.errors.RateLimitException) {
            return new IOException("Anthropic 触发限流（HTTP 429），已耗尽重试，请稍后再试：" + e.getMessage(), e);
        }
        if (e instanceof AnthropicServiceException se) {
            return new IOException("Anthropic 服务端错误（HTTP " + se.statusCode() + "）：" + se.getMessage(), e);
        }
        if (e instanceof AnthropicIoException) {
            if (isTimeout(e)) {
                return new IOException("Anthropic 请求超时：" + e.getMessage(), e);
            }
            return new IOException("Anthropic 网络或流式传输异常：" + e.getMessage(), e);
        }
        return new IOException("Anthropic SDK 调用失败：" + e.getMessage(), e);
    }

    private static boolean isTimeout(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SocketTimeoutException || cur instanceof InterruptedIOException) {
                return true;
            }
        }
        return false;
    }
}
