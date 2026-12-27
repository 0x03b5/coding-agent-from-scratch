package io.github.x03b5.agent;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证本地/云端配置优先级（CLI > 环境变量 > 默认值）、密钥隔离与三协议 URL 归一化。
 */
class LocalConfigTest {

    @Test
    void localDefaultsUseSplashPresetAndDummyKey() {
        AgentContext.LocalConfig config = AgentContext.resolveLocalConfig(null, null, Map.of());
        assertEquals(URI.create("http://127.0.0.1:18354/v1"), config.baseUrl());
        assertEquals("local/qwen4", config.model());
        assertEquals("local", config.apiKey());
    }

    @Test
    void localModeReadsLocalEnvVarsAndStrictlyIgnoresCloudKeys() {
        Map<String, String> env = Map.of(
                "OPENAI_API_KEY", "sk-cloud-openai-secret",
                "ANTHROPIC_API_KEY", "sk-ant-cloud-secret",
                "OPENAI_BASE_URL", "https://api.openai.com/v1",
                "OPENAI_MODEL", "gpt-5",
                "ANTHROPIC_BASE_URL", "https://api.anthropic.com",
                "ANTHROPIC_MODEL", "claude-sonnet",
                "LOCAL_BASE_URL", "http://127.0.0.1:11434/v1",
                "LOCAL_MODEL", "qwen2.5:14b"
        );
        AgentContext.LocalConfig config = AgentContext.resolveLocalConfig(null, null, env);
        assertEquals(URI.create("http://127.0.0.1:11434/v1"), config.baseUrl());
        assertEquals("qwen2.5:14b", config.model());
        assertEquals("local", config.apiKey(), "未设置 LOCAL_API_KEY 时不得回退读取云端密钥");
    }

    @Test
    void localModeRespectsLocalApiKeyAndFallsBackWhenBlank() {
        AgentContext.LocalConfig custom = AgentContext.resolveLocalConfig(null, null, Map.of(
                "LOCAL_API_KEY", "my-vllm-token",
                "OPENAI_API_KEY", "sk-cloud-secret"
        ));
        assertEquals("my-vllm-token", custom.apiKey());

        AgentContext.LocalConfig blank = AgentContext.resolveLocalConfig(null, null, Map.of(
                "LOCAL_BASE_URL", "   ",
                "LOCAL_MODEL", "",
                "LOCAL_API_KEY", "  ",
                "OPENAI_API_KEY", "sk-cloud-secret"
        ));
        assertEquals(URI.create("http://127.0.0.1:18354/v1"), blank.baseUrl());
        assertEquals("local/qwen4", blank.model());
        assertEquals("local", blank.apiKey());
    }

    @Test
    void cliFlagsOverrideLocalEnvVarsAndDefaults() {
        Map<String, String> env = Map.of(
                "LOCAL_BASE_URL", "http://127.0.0.1:11434/v1",
                "LOCAL_MODEL", "qwen2.5:7b",
                "LOCAL_API_KEY", "env-local-key"
        );
        AgentContext.LocalConfig config = AgentContext.resolveLocalConfig(
                "http://127.0.0.1:1234/v1", "lmstudio-qwen", env);
        assertEquals(URI.create("http://127.0.0.1:1234/v1"), config.baseUrl());
        assertEquals("lmstudio-qwen", config.model());
        assertEquals("env-local-key", config.apiKey());
    }

    @Test
    void remoteConfigFollowsCliThenEnvThenDefaultPrecedence() {
        Map<String, String> openAiEnv = Map.of(
                "OPENAI_API_KEY", "sk-openai",
                "OPENAI_BASE_URL", "https://proxy.example.com/v1",
                "OPENAI_MODEL", "gpt-env"
        );
        AgentContext.RemoteConfig fromEnv = AgentContext.resolveRemoteConfig("chat", null, null, openAiEnv);
        assertEquals(URI.create("https://proxy.example.com/v1"), fromEnv.baseUrl());
        assertEquals("gpt-env", fromEnv.model());
        assertEquals("sk-openai", fromEnv.apiKey());

        AgentContext.RemoteConfig fromCli = AgentContext.resolveRemoteConfig(
                "responses", "http://127.0.0.1:8000/v1", "gpt-cli", openAiEnv);
        assertEquals(URI.create("http://127.0.0.1:8000/v1"), fromCli.baseUrl());
        assertEquals("gpt-cli", fromCli.model());

        AgentContext.RemoteConfig openAiDefaultBase = AgentContext.resolveRemoteConfig(
                "chat", null, "gpt-cli", Map.of("OPENAI_API_KEY", "sk-openai"));
        assertEquals(URI.create("https://api.openai.com/v1"), openAiDefaultBase.baseUrl());
        assertEquals("gpt-cli", openAiDefaultBase.model());

        Map<String, String> anthropicLegacyEnv = Map.of(
                "ANTHROPIC_API_KEY", "sk-ant",
                "ANTHROPIC_MESSAGES_URL", "https://legacy.example.com/v1/messages",
                "ANTHROPIC_MODEL", "claude-env"
        );
        AgentContext.RemoteConfig anthropicLegacy = AgentContext.resolveRemoteConfig(
                "anthropic", null, null, anthropicLegacyEnv);
        assertEquals(URI.create("https://legacy.example.com/v1/messages"), anthropicLegacy.baseUrl());
        assertEquals("claude-env", anthropicLegacy.model());

        AgentContext.RemoteConfig anthropicCli = AgentContext.resolveRemoteConfig(
                "anthropic", "https://cli.example.com/v1", "claude-cli", anthropicLegacyEnv);
        assertEquals(URI.create("https://cli.example.com/v1"), anthropicCli.baseUrl());
        assertEquals("claude-cli", anthropicCli.model());

        assertThrows(IllegalArgumentException.class,
                () -> AgentContext.resolveRemoteConfig("chat", null, null, Map.of("OPENAI_API_KEY", "sk-openai")));
        assertThrows(IllegalArgumentException.class,
                () -> AgentContext.resolveRemoteConfig("anthropic", null, "claude-cli", Map.of()));
    }

    @Test
    void parsesBaseUrlAndModelCliFlagsBothSeparateAndInline() {
        AgentContext.CliOptions separate = AgentContext.parseArgs(new String[]{
                "--local", "chat", "--base-url", "http://127.0.0.1:11434/v1", "--model", "qwen2.5:14b", "你好"
        });
        assertTrue(separate.local());
        assertEquals("http://127.0.0.1:11434/v1", separate.baseUrl());
        assertEquals("qwen2.5:14b", separate.model());
        assertEquals(List.of("chat", "你好"), separate.positional());

        AgentContext.CliOptions inline = AgentContext.parseArgs(new String[]{
                "--local", "--base-url=http://127.0.0.1:1234/v1", "--model=qwen3-8b", "anthropic"
        });
        assertEquals("http://127.0.0.1:1234/v1", inline.baseUrl());
        assertEquals("qwen3-8b", inline.model());
        assertEquals(List.of("anthropic"), inline.positional());

        assertThrows(IllegalArgumentException.class, () -> AgentContext.parseArgs(new String[]{"--base-url"}));
        assertThrows(IllegalArgumentException.class, () -> AgentContext.parseArgs(new String[]{"--model="}));
    }

    @Test
    void normalizesUrlsCleanlyAcrossAllThreeProtocols() {
        // Splash / Ollama / LM Studio / vLLM 标准 /v1 端点
        for (String base : List.of(
                "http://127.0.0.1:18354/v1",
                "http://127.0.0.1:11434/v1",
                "http://127.0.0.1:1234/v1",
                "http://127.0.0.1:8000/v1")) {
            URI uri = URI.create(base);
            URI withSlash = URI.create(base + "/");
            String hostOnly = base.substring(0, base.length() - "/v1".length());

            assertEquals(base, OpenAiChatClient.normalizeBaseUrl(uri));
            assertEquals(base, OpenAiChatClient.normalizeBaseUrl(withSlash));
            assertEquals(base, OpenAiChatClient.normalizeBaseUrl(URI.create(hostOnly)));
            assertEquals(base, OpenAiChatClient.normalizeBaseUrl(URI.create(base + "/chat/completions")));

            assertEquals(base, OpenAiResponsesClient.normalizeBaseUrl(uri));
            assertEquals(base, OpenAiResponsesClient.normalizeBaseUrl(withSlash));
            assertEquals(base, OpenAiResponsesClient.normalizeBaseUrl(URI.create(hostOnly)));
            assertEquals(base, OpenAiResponsesClient.normalizeBaseUrl(URI.create(base + "/responses")));

            assertEquals(hostOnly, AnthropicClient.normalizeBaseUrl(uri));
            assertEquals(hostOnly, AnthropicClient.normalizeBaseUrl(withSlash));
            assertEquals(hostOnly, AnthropicClient.normalizeBaseUrl(URI.create(hostOnly)));
            assertEquals(hostOnly, AnthropicClient.normalizeBaseUrl(URI.create(base + "/messages")));
            assertEquals(hostOnly, AnthropicClient.normalizeBaseUrl(URI.create(base + "/messages/")));
        }

        // 自定义非空前缀路径（如代理网关）保持原样，不误加 /v1
        assertEquals("https://openrouter.ai/api/v1",
                OpenAiChatClient.normalizeBaseUrl(URI.create("https://openrouter.ai/api/v1/")));
        assertEquals("https://gateway.example.com/custom",
                OpenAiResponsesClient.normalizeBaseUrl(URI.create("https://gateway.example.com/custom")));
    }

    @Test
    void rejectsMalformedBaseUrl() {
        assertThrows(IllegalArgumentException.class,
                () -> AgentContext.resolveLocalConfig("not-a-url", null, Map.of()));
    }
}
