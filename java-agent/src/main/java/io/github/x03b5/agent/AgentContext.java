package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.DefaultTools;
import io.github.x03b5.agent.tools.Workspace;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class AgentContext {
    static final String DEFAULT_LOCAL_BASE_URL = "http://127.0.0.1:18354/v1";
    static final String DEFAULT_LOCAL_MODEL = "local/qwen4";
    static final String DEFAULT_LOCAL_API_KEY = SdkSupport.LOCAL_DUMMY_API_KEY;
    static final String DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1";
    static final String DEFAULT_ANTHROPIC_BASE_URL = "https://api.anthropic.com";

    record LocalConfig(URI baseUrl, String model, String apiKey) {
    }

    record RemoteConfig(URI baseUrl, String model, String apiKey) {
    }

    record CliOptions(
            boolean stream,
            boolean local,
            boolean interactive,
            boolean autoApprove,
            Path workspacePath,
            Path auditLogPath,
            Duration timeout,
            int maxRetries,
            String baseUrl,
            String model,
            List<String> positional) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            runOfflineDemo();
            return;
        }
        CliOptions options = parseArgs(args);
        var positional = new ArrayList<>(options.positional());

        String protocol = options.local() ? (positional.isEmpty() ? "chat" : positional.removeFirst())
                : System.getenv().getOrDefault("AGENT_PROTOCOL", "anthropic");
        Workspace workspace = new Workspace(options.workspacePath());
        List<AgentTool> tools = DefaultTools.create(workspace);
        ToolApprover approver = options.autoApprove() ? ToolApprover.ALLOW_ALL : interactiveApprover();
        AuditLogger auditLogger = options.auditLogPath() == null
                ? AuditLogger.NOOP
                : new JsonlAuditLogger(options.auditLogPath());
        LlmClient client;
        String endpointSummary;
        if (options.local()) {
            LocalConfig localConfig = resolveLocalConfig(options.baseUrl(), options.model(), System.getenv());
            client = localClient(protocol, localConfig, options.timeout(), options.maxRetries());
            endpointSummary = localConfig.baseUrl() + " (" + localConfig.model() + ")";
        } else {
            RemoteConfig remoteConfig = resolveRemoteConfig(protocol, options.baseUrl(), options.model(), System.getenv());
            client = createClient(protocol, remoteConfig.baseUrl(), remoteConfig.apiKey(), remoteConfig.model(),
                    options.timeout(), options.maxRetries());
            endpointSummary = remoteConfig.baseUrl() + " (" + remoteConfig.model() + ")";
        }
        var agent = new Agent(client, tools, approver, auditLogger);

        if (!positional.isEmpty()) {
            ask(agent, String.join(" ", positional), options.stream());
        }
        if (!options.interactive() && !positional.isEmpty()) {
            return;
        }

        IO.println("工作目录：" + workspace.root());
        IO.println("模型配置：" + endpointSummary);
        IO.println("SDK 配置：timeout=" + options.timeout().toSeconds() + "s, maxRetries=" + options.maxRetries()
                + (options.auditLogPath() == null ? "" : ", auditLog=" + options.auditLogPath().toAbsolutePath().normalize()));
        if (options.autoApprove()) {
            IO.println("注意：已启用 --auto-approve，写入与 Shell 工具将自动放行。");
        }
        IO.println("多轮对话（" + protocol + "），/usage 查看用量，/reset 清空上下文与会话授权，/exit 退出。");
        while (true) {
            String input = IO.readln("你> ");
            if (input == null || input.equals("/exit")) return;
            if (input.isBlank()) continue;
            if (input.equals("/usage")) {
                IO.println(agent.usage().format());
                continue;
            }
            if (input.equals("/reset")) {
                agent.reset();
                IO.println("已清空上下文、用量统计与本会话已记住的工具授权。");
                continue;
            }
            try {
                ask(agent, input, options.stream());
            } catch (IOException | IllegalStateException e) {
                System.err.println("本轮未保存：" + e.getMessage());
            }
        }
    }

    static CliOptions parseArgs(String[] args) {
        boolean stream = true;
        boolean local = false;
        boolean interactive = false;
        boolean autoApprove = false;
        Path workspacePath = Path.of(".");
        Path auditLogPath = null;
        Duration timeout = SdkSupport.DEFAULT_TIMEOUT;
        int maxRetries = SdkSupport.DEFAULT_MAX_RETRIES;
        String baseUrl = null;
        String model = null;
        var positional = new ArrayList<String>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--no-stream" -> stream = false;
                case "--local" -> local = true;
                case "--interactive" -> interactive = true;
                case "--auto-approve" -> autoApprove = true;
                case "--workspace" -> workspacePath = Path.of(requireFlagValue(args, ++i, "--workspace"));
                case "--audit-log" -> auditLogPath = Path.of(requireFlagValue(args, ++i, "--audit-log"));
                case "--timeout" -> timeout = parseTimeoutSeconds(requireFlagValue(args, ++i, "--timeout"));
                case "--max-retries" -> maxRetries = parseNonNegativeInt(requireFlagValue(args, ++i, "--max-retries"), "--max-retries");
                case "--base-url" -> baseUrl = requireFlagValue(args, ++i, "--base-url");
                case "--model" -> model = requireFlagValue(args, ++i, "--model");
                default -> {
                    if (arg.startsWith("--workspace=")) {
                        workspacePath = Path.of(requireInlineValue(arg, "--workspace="));
                    } else if (arg.startsWith("--audit-log=")) {
                        auditLogPath = Path.of(requireInlineValue(arg, "--audit-log="));
                    } else if (arg.startsWith("--timeout=")) {
                        timeout = parseTimeoutSeconds(requireInlineValue(arg, "--timeout="));
                    } else if (arg.startsWith("--max-retries=")) {
                        maxRetries = parseNonNegativeInt(requireInlineValue(arg, "--max-retries="), "--max-retries");
                    } else if (arg.startsWith("--base-url=")) {
                        baseUrl = requireInlineValue(arg, "--base-url=");
                    } else if (arg.startsWith("--model=")) {
                        model = requireInlineValue(arg, "--model=");
                    } else {
                        positional.add(arg);
                    }
                }
            }
        }
        return new CliOptions(
                stream,
                local,
                interactive,
                autoApprove,
                workspacePath,
                auditLogPath,
                timeout,
                maxRetries,
                baseUrl,
                model,
                List.copyOf(positional));
    }

    static ToolApprover interactiveApprover() {
        return request -> {
            IO.println();
            IO.println("需要审批工具调用：[" + request.risk() + "] " + request.toolName());
            IO.println("操作摘要：" + request.summary());
            String answer = IO.readln("[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n): ");
            return parseApprovalDecision(answer);
        };
    }

    static ApprovalDecision parseApprovalDecision(String answer) {
        if (answer == null) {
            return ApprovalDecision.DENY;
        }
        return switch (answer.trim().toLowerCase(Locale.ROOT)) {
            case "y", "yes" -> ApprovalDecision.ALLOW_ONCE;
            case "a", "always" -> ApprovalDecision.ALLOW_SESSION;
            default -> ApprovalDecision.DENY;
        };
    }

    private static String requireFlagValue(String[] args, int index, String flag) {
        if (index >= args.length || args[index].isBlank()) {
            throw new IllegalArgumentException("缺少 " + flag + " 参数值");
        }
        return args[index];
    }

    private static String requireInlineValue(String arg, String prefix) {
        String value = arg.substring(prefix.length());
        if (value.isBlank()) {
            throw new IllegalArgumentException("缺少 " + prefix.substring(0, prefix.length() - 1) + " 参数值");
        }
        return value;
    }

    private static Duration parseTimeoutSeconds(String raw) {
        int seconds = parseNonNegativeInt(raw, "--timeout");
        if (seconds < 1) {
            throw new IllegalArgumentException("--timeout 必须大于等于 1 秒");
        }
        return Duration.ofSeconds(seconds);
    }

    private static int parseNonNegativeInt(String raw, String flag) {
        try {
            int value = Integer.parseInt(raw.trim());
            if (value < 0) {
                throw new IllegalArgumentException(flag + " 不能为负数");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " 必须是整数：" + raw);
        }
    }

    private static void ask(Agent agent, String question, boolean stream) throws IOException, InterruptedException {
        IO.print("助手> ");
        try {
            if (stream) {
                agent.send(question, IO::print);
            } else {
                var history = agent.send(question);
                IO.print(((AssistantMessage) history.getLast()).message());
            }
        } finally {
            IO.println();
        }
    }

    // 本地模式严格隔离云服务密钥：不读取 OPENAI_API_KEY / ANTHROPIC_API_KEY，仅使用 LOCAL_API_KEY（默认 "local"）。
    static LocalConfig resolveLocalConfig(String cliBaseUrl, String cliModel, Map<String, String> env) {
        Map<String, String> safeEnv = env == null ? Map.of() : env;
        String rawBaseUrl = firstNonBlank(cliBaseUrl, safeEnv.get("LOCAL_BASE_URL"), DEFAULT_LOCAL_BASE_URL);
        String model = firstNonBlank(cliModel, safeEnv.get("LOCAL_MODEL"), DEFAULT_LOCAL_MODEL);
        String apiKey = firstNonBlank(safeEnv.get("LOCAL_API_KEY"), DEFAULT_LOCAL_API_KEY);
        return new LocalConfig(parseBaseUrl(rawBaseUrl), model.trim(), apiKey.trim());
    }

    static RemoteConfig resolveRemoteConfig(
            String protocol, String cliBaseUrl, String cliModel, Map<String, String> env) {
        Map<String, String> safeEnv = env == null ? Map.of() : env;
        return switch (protocol) {
            case "anthropic" -> {
                String rawBase = firstNonBlank(
                        cliBaseUrl,
                        safeEnv.get("ANTHROPIC_BASE_URL"),
                        safeEnv.get("ANTHROPIC_MESSAGES_URL"),
                        DEFAULT_ANTHROPIC_BASE_URL);
                String key = required(safeEnv, "ANTHROPIC_API_KEY");
                String model = firstNonBlank(cliModel, safeEnv.get("ANTHROPIC_MODEL"));
                if (model == null) {
                    throw new IllegalArgumentException("请设置 ANTHROPIC_MODEL 或传入 --model");
                }
                yield new RemoteConfig(parseBaseUrl(rawBase), model.trim(), key.trim());
            }
            case "chat", "responses" -> {
                String rawBase = firstNonBlank(cliBaseUrl, safeEnv.get("OPENAI_BASE_URL"), DEFAULT_OPENAI_BASE_URL);
                String key = required(safeEnv, "OPENAI_API_KEY");
                String model = firstNonBlank(cliModel, safeEnv.get("OPENAI_MODEL"));
                if (model == null) {
                    throw new IllegalArgumentException("请设置 OPENAI_MODEL 或传入 --model");
                }
                yield new RemoteConfig(parseBaseUrl(rawBase), model.trim(), key.trim());
            }
            default -> throw new IllegalArgumentException("协议应为 chat、responses 或 anthropic");
        };
    }

    static LlmClient splash(String protocol) {
        return splash(protocol, SdkSupport.DEFAULT_TIMEOUT, SdkSupport.DEFAULT_MAX_RETRIES);
    }

    static LlmClient splash(String protocol, Duration timeout, int maxRetries) {
        return localClient(protocol, resolveLocalConfig(null, null, System.getenv()), timeout, maxRetries);
    }

    static LlmClient localClient(String protocol, LocalConfig config, Duration timeout, int maxRetries) {
        return createClient(protocol, config.baseUrl(), config.apiKey(), config.model(), timeout, maxRetries);
    }

    private static LlmClient createClient(
            String protocol, URI baseUrl, String apiKey, String model, Duration timeout, int maxRetries) {
        return switch (protocol) {
            case "chat" -> new OpenAiChatClient(baseUrl, apiKey, model, timeout, maxRetries);
            case "responses" -> new OpenAiResponsesClient(baseUrl, apiKey, model, timeout, maxRetries);
            case "anthropic" -> new AnthropicClient(baseUrl, apiKey, model, timeout, maxRetries);
            default -> throw new IllegalArgumentException("协议应为 chat、responses 或 anthropic");
        };
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static URI parseBaseUrl(String raw) {
        try {
            URI uri = URI.create(raw.trim());
            if (uri.getScheme() == null || uri.getHost() == null) {
                throw new IllegalArgumentException("无效的 base URL（需包含协议与主机，如 http://127.0.0.1:11434/v1）：" + raw);
            }
            return uri;
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("无效的 base URL")) {
                throw e;
            }
            throw new IllegalArgumentException("无效的 base URL：" + raw, e);
        }
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("请设置 " + name);
        return value;
    }

    /**
     * 离线演示（prod-sdk）：在临时目录内演练只读自动放行、写入审批、编辑拒绝、Token 用量统计与 JSONL 工具审计日志。
     */
    private static void runOfflineDemo() throws IOException, InterruptedException {
        Path tempDir = Files.createTempDirectory("java-agent-prod-sdk-demo-");
        try {
            Files.writeString(tempDir.resolve("README.txt"),
                    "Hello from prod-sdk demo!\nWorkspace sandbox + observability.\n", StandardCharsets.UTF_8);
            Path auditFile = tempDir.resolve("audit.jsonl");
            Workspace workspace = new Workspace(tempDir);
            List<AgentTool> tools = DefaultTools.create(workspace);
            var auditLogger = new JsonlAuditLogger(auditFile);

            IO.println("离线演示（prod-sdk）：模型回复为脚本模拟，工具、用量统计与 JSONL 审计在临时目录真实执行，无需 API Key。");
            IO.println("临时工作目录：" + workspace.root());

            ToolApprover demoApprover = request -> {
                ApprovalDecision decision = switch (request.toolName()) {
                    case "write_file" -> ApprovalDecision.ALLOW_ONCE;
                    default -> ApprovalDecision.DENY;
                };
                IO.println("[审批演示] [" + request.risk() + "] " + request.toolName()
                        + " -> " + request.summary() + " => " + decision);
                return decision;
            };

            var demo = new Agent(AgentContext::demoReply, tools, demoApprover, auditLogger);
            List<Message> history = demo.send("检查当前工作目录，创建 notes.txt，并尝试修改 README.txt。");
            for (Message message : history) {
                if (message instanceof SystemMessage) continue;
                IO.println(message);
            }
            IO.println(demo.usage().format());
            IO.println("JSONL 审计日志（" + Files.readAllLines(auditFile).size() + " 条）：");
            Files.readAllLines(auditFile).forEach(line -> IO.println("  " + line));
            IO.println("验证 README.txt 未被修改：" + Files.readString(workspace.root().resolve("README.txt")).trim());
            IO.println("验证 notes.txt 已写入：" + Files.readString(workspace.root().resolve("notes.txt")).trim());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static AssistantMessage demoReply(List<Message> messages, List<AgentTool> tools) {
        long toolTurns = messages.stream().filter(m -> m instanceof ToolResults).count();
        return switch ((int) toolTurns) {
            case 0 -> new AssistantMessage("先查看目录并读取 README.txt（只读工具自动执行）。", List.of(
                    new ToolCall("demo-1", "list_files", JsonNodeFactory.instance.objectNode()),
                    new ToolCall("demo-2", "read_file", JsonNodeFactory.instance.objectNode().put("path", "README.txt"))
            ), null, Usage.of(120, 35), 18);
            case 1 -> new AssistantMessage("接下来写入 notes.txt（需要审批）。", List.of(
                    new ToolCall("demo-3", "write_file", JsonNodeFactory.instance.objectNode()
                            .put("path", "notes.txt")
                            .put("content", "prod-sdk demo note\n"))
            ), null, Usage.of(180, 42), 21);
            case 2 -> new AssistantMessage("现在尝试修改 README.txt（演示用户拒绝审批）。", List.of(
                    new ToolCall("demo-4", "edit_file", JsonNodeFactory.instance.objectNode()
                            .put("path", "README.txt")
                            .put("old_text", "Hello")
                            .put("new_text", "Hi"))
            ), null, Usage.of(220, 38), 19);
            default -> {
                ToolResults last = (ToolResults) messages.getLast();
                String deniedReason = last.results().getFirst().content();
                yield new AssistantMessage("演示完成：已自动执行只读工具 list_files/read_file，已获批创建 notes.txt；"
                        + "由于「" + deniedReason + "」，已保留 README.txt 原样不变。",
                        List.of(), null, Usage.of(260, 64), 24);
            }
        };
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        }
    }
}
