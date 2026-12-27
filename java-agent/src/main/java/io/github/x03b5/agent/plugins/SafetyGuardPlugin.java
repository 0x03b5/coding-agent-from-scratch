package io.github.x03b5.agent.plugins;

import io.github.x03b5.agent.hooks.HookDecision;
import io.github.x03b5.agent.hooks.ToolHookContext;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 默认内置安全护栏插件（{@code safety-guard}）：
 * <ul>
 *   <li>拦截高危破坏性 Shell 命令（如 {@code rm -rf /}、{@code rm -rf ~}、{@code mkfs}、{@code dd if=}、Fork 炸弹）；</li>
 *   <li>禁止 {@code write_file} / {@code edit_file} 写入敏感凭证或私钥文件（{@code .env}、{@code .env.*}（放行 {@code .env.example}）、{@code id_rsa}、{@code *.pem}、{@code *.key}）。</li>
 * </ul>
 * 由于 BeforeToolHook 在权限审批前运行，即使启用 {@code --auto-approve} 仍会生效。
 */
public final class SafetyGuardPlugin implements AgentPlugin {

    private record Rule(Pattern pattern, String reason) {
    }

    private static final List<Rule> DANGEROUS_SHELL_RULES = List.of(
            new Rule(
                    Pattern.compile("(?i)(^|[;&|]\\s*)rm\\s+.*(-[a-z]*r[a-z]*f[a-z]*|-[a-z]*f[a-z]*r[a-z]*|-r\\s+-f|-f\\s+-r)\\s+(--no-preserve-root\\s+)?(/(\\*|\\s|$|[;&|])|~(/|\\*|\\s|$|[;&|])|\\$HOME(/|\\*|\\s|$|[;&|]))"),
                    "禁止对根目录或主目录执行递归强制删除（rm -rf / 或 ~）"),
            new Rule(
                    Pattern.compile("(?i)\\bmkfs(\\.[a-z0-9_+-]+)?\\b"),
                    "禁止执行磁盘格式化命令（mkfs）"),
            new Rule(
                    Pattern.compile("(?i)\\bdd\\b.*\\bif="),
                    "禁止执行底层块设备写入命令（dd if=）"),
            new Rule(
                    Pattern.compile(":\\(\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*}\\s*;\\s*:"),
                    "禁止执行 Fork 炸弹命令")
    );

    @Override
    public String name() {
        return "safety-guard";
    }

    @Override
    public String description() {
        return "拦截危险 Shell 命令及敏感凭证文件（.env/id_rsa/*.pem/*.key）写入";
    }

    @Override
    public void register(PluginContext ctx) {
        ctx.addBeforeToolHook(this::check);
    }

    HookDecision check(ToolHookContext ctx) {
        if (ctx == null || ctx.input() == null) {
            return HookDecision.allow();
        }
        return switch (ctx.toolName()) {
            case "shell" -> checkShell(ctx.input().path("command").asText(""));
            case "write_file", "edit_file" -> checkSensitivePath(ctx.input().path("path").asText(""));
            default -> HookDecision.allow();
        };
    }

    private HookDecision checkShell(String command) {
        if (command == null || command.isBlank()) {
            return HookDecision.allow();
        }
        for (Rule rule : DANGEROUS_SHELL_RULES) {
            if (rule.pattern().matcher(command).find()) {
                return HookDecision.block(rule.reason());
            }
        }
        return HookDecision.allow();
    }

    private HookDecision checkSensitivePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return HookDecision.allow();
        }
        String normalized = rawPath.trim().replace('\\', '/');
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        int slash = normalized.lastIndexOf('/');
        String fileName = (slash >= 0 ? normalized.substring(slash + 1) : normalized).toLowerCase(Locale.ROOT);

        if (fileName.equals(".env")) {
            return HookDecision.block("禁止修改敏感环境配置文件（" + rawPath + "）");
        }
        if (fileName.startsWith(".env.") && !fileName.equals(".env.example")) {
            return HookDecision.block("禁止修改敏感环境配置文件（" + rawPath + "，仅允许 .env.example）");
        }
        if (fileName.equals("id_rsa") || fileName.endsWith(".pem") || fileName.endsWith(".key")) {
            return HookDecision.block("禁止修改私钥或证书敏感文件（" + rawPath + "）");
        }
        return HookDecision.allow();
    }
}
