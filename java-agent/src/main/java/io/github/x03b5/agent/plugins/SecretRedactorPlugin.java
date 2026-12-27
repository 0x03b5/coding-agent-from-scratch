package io.github.x03b5.agent.plugins;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 默认内置密钥脱敏插件（{@code secret-redactor}）：
 * 在工具结果回填给 LLM 之前，将输出中常见的 API Key / Token 替换为 {@code [REDACTED]}。
 */
public final class SecretRedactorPlugin implements AgentPlugin {
    public static final String REDACTED = "[REDACTED]";

    private static final List<Pattern> SECRET_PATTERNS = List.of(
            // Anthropic API Key（需在通用 sk- 之前匹配，避免只截断前缀）
            Pattern.compile("(?<![A-Za-z0-9_])sk-ant-[A-Za-z0-9_-]{6,}"),
            // OpenAI / 常见 sk- 密钥（如 sk-demo-... / sk-proj-...）
            Pattern.compile("(?<![A-Za-z0-9_])sk-[A-Za-z0-9_-]{6,}"),
            // GitHub Personal Access Token / OAuth Token
            Pattern.compile("(?<![A-Za-z0-9_])ghp_[A-Za-z0-9]{8,}"),
            Pattern.compile("(?<![A-Za-z0-9_])gho_[A-Za-z0-9]{8,}"),
            // AWS Access Key ID
            Pattern.compile("(?<![A-Za-z0-9_])AKIA[0-9A-Z]{16}(?![A-Za-z0-9_])")
    );

    @Override
    public String name() {
        return "secret-redactor";
    }

    @Override
    public String description() {
        return "自动将工具输出中的 sk-ant-/sk-/ghp_/gho_/AKIA 等密钥脱敏为 [REDACTED]";
    }

    @Override
    public void register(PluginContext ctx) {
        ctx.addAfterToolHook(after -> redact(after.output()));
    }

    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        for (Pattern pattern : SECRET_PATTERNS) {
            result = pattern.matcher(result).replaceAll(REDACTED);
        }
        return result;
    }
}
