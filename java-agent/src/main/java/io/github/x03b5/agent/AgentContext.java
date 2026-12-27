package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.hooks.ShellHookLoader;
import io.github.x03b5.agent.plugins.ConsoleTracerPlugin;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.plugins.SafetyGuardPlugin;
import io.github.x03b5.agent.plugins.SecretRedactorPlugin;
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
import java.util.Optional;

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
            String sessionId,
            Path sessionDir,
            boolean resume,
            int maxContextTokens,
            Path hooksPath,
            boolean traceEvents,
            boolean noDefaultPlugins,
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
        List<AgentTool> baseTools = DefaultTools.create(workspace);
        var eventBus = new EventBus();
        var hookRegistry = new HookRegistry();
        var pluginManager = new PluginManager(baseTools, eventBus, hookRegistry);

        if (!options.noDefaultPlugins()) {
            pluginManager.register(new SafetyGuardPlugin());
            pluginManager.register(new SecretRedactorPlugin());
        }
        if (options.traceEvents()) {
            pluginManager.register(new ConsoleTracerPlugin());
        }

        Optional<ShellHookLoader.LoadResult> shellHooksLoaded = options.hooksPath() != null
                ? Optional.of(ShellHookLoader.load(options.hooksPath(), workspace.root(), hookRegistry))
                : ShellHookLoader.loadDefaultIfPresent(workspace.root(), hookRegistry);

        ToolApprover approver = options.autoApprove() ? ToolApprover.ALLOW_ALL : interactiveApprover();
        AuditLogger auditLogger = options.auditLogPath() == null
                ? AuditLogger.NOOP
                : new JsonlAuditLogger(options.auditLogPath());

        LlmClient client;
        String resolvedModel;
        String endpointSummary;
        if (options.local()) {
            LocalConfig localConfig = resolveLocalConfig(options.baseUrl(), options.model(), System.getenv());
            client = localClient(protocol, localConfig, options.timeout(), options.maxRetries());
            resolvedModel = localConfig.model();
            endpointSummary = localConfig.baseUrl() + " (" + localConfig.model() + ")";
        } else {
            RemoteConfig remoteConfig = resolveRemoteConfig(protocol, options.baseUrl(), options.model(), System.getenv());
            client = createClient(protocol, remoteConfig.baseUrl(), remoteConfig.apiKey(), remoteConfig.model(),
                    options.timeout(), options.maxRetries());
            resolvedModel = remoteConfig.model();
            endpointSummary = remoteConfig.baseUrl() + " (" + remoteConfig.model() + ")";
        }

        Path sessionDir = options.sessionDir() != null
                ? options.sessionDir()
                : workspace.root().resolve(".agent").resolve("sessions");
        boolean sessionMode = options.interactive()
                || positional.isEmpty()
                || options.sessionId() != null
                || options.resume()
                || options.sessionDir() != null;
        SessionStore sessionStore = sessionMode ? new SessionStore(sessionDir) : null;
        ContextCompactor compactor = new ContextCompactor(options.maxContextTokens());
        String initialSessionId = options.sessionId() != null
                ? options.sessionId()
                : SessionStore.generateSessionId();

        var agent = new Agent(
                client, pluginManager, approver, auditLogger, compactor, sessionStore, initialSessionId, protocol, resolvedModel);

        boolean resumed = false;
        if (sessionStore != null) {
            if (options.sessionId() != null) {
                resumed = agent.loadSession(options.sessionId());
            } else if (options.resume()) {
                Optional<SessionRecord> latest = sessionStore.findLatest();
                if (latest.isPresent()) {
                    agent.restore(latest.get());
                    resumed = true;
                }
            }
        }

        if (!positional.isEmpty()) {
            ask(agent, String.join(" ", positional), options.stream());
        }
        if (!options.interactive() && !positional.isEmpty()) {
            return;
        }

        IO.println("工作目录：" + workspace.root());
        IO.println("模型配置：" + endpointSummary);
        IO.println("会话配置：id=" + agent.sessionId()
                + ", dir=" + sessionStore.directory()
                + ", maxContext=" + options.maxContextTokens());
        IO.println("扩展配置：plugins=" + pluginManager.plugins().size()
                + ", beforeHooks=" + hookRegistry.beforeToolHookCount()
                + ", afterHooks=" + hookRegistry.afterToolHookCount()
                + ", listeners=" + eventBus.listenerCount()
                + shellHooksLoaded.map(r -> ", shellHooks=" + r.source() + "(" + r.totalCount() + ")").orElse(""));
        if (resumed) {
            IO.println("已恢复历史会话：" + agent.contextStats().format() + " | " + agent.usage().format());
        }
        IO.println("SDK 配置：timeout=" + options.timeout().toSeconds() + "s, maxRetries=" + options.maxRetries()
                + (options.auditLogPath() == null ? "" : ", auditLog=" + options.auditLogPath().toAbsolutePath().normalize()));
        if (options.autoApprove()) {
            IO.println("注意：已启用 --auto-approve，写入与 Shell 工具将自动放行（safety-guard 插件仍会拦截高危操作）。");
        }
        IO.println("多轮对话（" + protocol + "），命令：/usage /compact /sessions /save /load <id> /plugins /events /reset /exit");
        while (true) {
            String input = IO.readln("你> ");
            if (input == null || input.equals("/exit")) return;
            if (input.isBlank()) continue;
            if (input.equals("/usage")) {
                IO.println("当前会话：" + agent.sessionId());
                IO.println(agent.usage().format());
                IO.println(agent.contextStats().format());
                continue;
            }
            if (input.equals("/plugins")) {
                IO.println(pluginManager.formatSummary());
                shellHooksLoaded.ifPresent(r -> IO.println(
                        "外部 Shell Hook：" + r.source() + "（before_tool=" + r.beforeCount()
                                + ", after_tool=" + r.afterCount() + "）"));
                continue;
            }
            if (input.equals("/events") || input.startsWith("/events ")) {
                int limit = EventBus.DEFAULT_BUFFER_SIZE;
                String arg = input.length() > 7 ? input.substring(7).trim() : "";
                if (!arg.isEmpty()) {
                    try {
                        limit = parsePositiveInt(arg, "/events");
                    } catch (IllegalArgumentException e) {
                        IO.println("用法：/events [条数]");
                        continue;
                    }
                }
                List<AgentEvent> events = agent.eventBus().recentEvents(limit);
                if (events.isEmpty()) {
                    IO.println("暂无已记录的生命周期事件。");
                } else {
                    IO.println("最近生命周期事件（" + events.size() + " 条）：");
                    for (AgentEvent event : events) {
                        IO.println("  " + event.format());
                    }
                }
                continue;
            }
            if (input.equals("/compact")) {
                try {
                    CompactionResult result = agent.compact();
                    if (result.compacted()) {
                        IO.println(String.format(
                                "上下文已压缩：消息 %d -> %d 条 | 估算 Token ~%d -> ~%d",
                                result.beforeMessages(), result.afterMessages(),
                                result.beforeTokens(), result.afterTokens()));
                    } else {
                        IO.println(String.format(
                                "当前轮次不足，无需压缩（消息 %d 条，估算 ~%d tokens）。",
                                result.beforeMessages(), result.beforeTokens()));
                    }
                } catch (IOException | IllegalStateException e) {
                    System.err.println("压缩失败：" + e.getMessage());
                }
                continue;
            }
            if (input.equals("/sessions")) {
                try {
                    List<SessionSummary> sessions = sessionStore.list();
                    if (sessions.isEmpty()) {
                        IO.println("暂无已保存的会话（目录：" + sessionStore.directory() + "）。");
                    } else {
                        for (SessionSummary s : sessions) {
                            String marker = s.sessionId().equals(agent.sessionId()) ? "* " : "  ";
                            IO.println(String.format(
                                    "%s%s | 更新=%s | 消息=%d | 总Token=%d | 压缩=%d",
                                    marker, s.sessionId(), s.updatedAt(),
                                    s.messageCount(), s.totalTokens(), s.compactions()));
                        }
                    }
                } catch (IOException e) {
                    System.err.println("读取会话列表失败：" + e.getMessage());
                }
                continue;
            }
            if (input.equals("/save")) {
                try {
                    Path saved = agent.saveSession();
                    IO.println("已保存会话 " + agent.sessionId() + " -> " + saved);
                } catch (IOException e) {
                    System.err.println("保存会话失败：" + e.getMessage());
                }
                continue;
            }
            if (input.equals("/load") || input.startsWith("/load ")) {
                String targetId = input.length() > 5 ? input.substring(5).trim() : "";
                if (targetId.isEmpty()) {
                    IO.println("用法：/load <session-id>");
                    continue;
                }
                try {
                    if (agent.loadSession(targetId)) {
                        IO.println("已加载会话 " + agent.sessionId() + "（已清空本会话已记住的工具授权）。");
                        IO.println(agent.contextStats().format());
                    } else {
                        IO.println("未找到会话：" + targetId);
                    }
                } catch (IllegalArgumentException | IOException e) {
                    System.err.println("加载会话失败：" + e.getMessage());
                }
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
        String sessionId = null;
        Path sessionDir = null;
        boolean resume = false;
        int maxContextTokens = ContextCompactor.DEFAULT_MAX_CONTEXT_TOKENS;
        Path hooksPath = null;
        boolean traceEvents = false;
        boolean noDefaultPlugins = false;
        var positional = new ArrayList<String>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--no-stream" -> stream = false;
                case "--local" -> local = true;
                case "--interactive" -> interactive = true;
                case "--auto-approve" -> autoApprove = true;
                case "--resume" -> resume = true;
                case "--trace-events" -> traceEvents = true;
                case "--no-default-plugins" -> noDefaultPlugins = true;
                case "--workspace" -> workspacePath = Path.of(requireFlagValue(args, ++i, "--workspace"));
                case "--audit-log" -> auditLogPath = Path.of(requireFlagValue(args, ++i, "--audit-log"));
                case "--timeout" -> timeout = parseTimeoutSeconds(requireFlagValue(args, ++i, "--timeout"));
                case "--max-retries" -> maxRetries = parseNonNegativeInt(requireFlagValue(args, ++i, "--max-retries"), "--max-retries");
                case "--base-url" -> baseUrl = requireFlagValue(args, ++i, "--base-url");
                case "--model" -> model = requireFlagValue(args, ++i, "--model");
                case "--session" -> sessionId = SessionStore.validateSessionId(requireFlagValue(args, ++i, "--session"));
                case "--session-dir" -> sessionDir = Path.of(requireFlagValue(args, ++i, "--session-dir"));
                case "--max-context-tokens" -> maxContextTokens = parsePositiveInt(
                        requireFlagValue(args, ++i, "--max-context-tokens"), "--max-context-tokens");
                case "--hooks" -> hooksPath = Path.of(requireFlagValue(args, ++i, "--hooks"));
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
                    } else if (arg.startsWith("--session=")) {
                        sessionId = SessionStore.validateSessionId(requireInlineValue(arg, "--session="));
                    } else if (arg.startsWith("--session-dir=")) {
                        sessionDir = Path.of(requireInlineValue(arg, "--session-dir="));
                    } else if (arg.startsWith("--max-context-tokens=")) {
                        maxContextTokens = parsePositiveInt(
                                requireInlineValue(arg, "--max-context-tokens="), "--max-context-tokens");
                    } else if (arg.startsWith("--hooks=")) {
                        hooksPath = Path.of(requireInlineValue(arg, "--hooks="));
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
                sessionId,
                sessionDir,
                resume,
                maxContextTokens,
                hooksPath,
                traceEvents,
                noDefaultPlugins,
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
        return Duration.ofSeconds(parsePositiveInt(raw, "--timeout"));
    }

    private static int parsePositiveInt(String raw, String flag) {
        int value = parseNonNegativeInt(raw, flag);
        if (value < 1) {
            throw new IllegalArgumentException(flag + " 必须大于等于 1");
        }
        return value;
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
     * 离线演示（stage-5-events-hooks）：在临时目录内完整演练
     * 插件与事件总线（safety-guard + secret-redactor）→ read_file 自动脱敏密钥 →
     * safety-guard 拦截 rm -rf / → 权限审批与写入 → 会话落盘/跨实例恢复 → 上下文压缩 → /plugins 与事件时间线。
     */
    private static void runOfflineDemo() throws IOException, InterruptedException {
        Path tempDir = Files.createTempDirectory("java-agent-stage-5-demo-");
        try {
            Files.writeString(tempDir.resolve("README.txt"),
                    "Hello from stage-5-events-hooks demo!\nDEMO_API_KEY=sk-demo-9876543210abcdef\n",
                    StandardCharsets.UTF_8);
            Path auditFile = tempDir.resolve("audit.jsonl");
            Path sessionDir = tempDir.resolve(".agent/sessions");
            Workspace workspace = new Workspace(tempDir);
            var auditLogger = new JsonlAuditLogger(auditFile);
            var sessionStore = new SessionStore(sessionDir);
            var compactor = new ContextCompactor(4096, ContextCompactor.DEFAULT_THRESHOLD_RATIO, 2);

            var eventBus = new EventBus();
            var hookRegistry = new HookRegistry();
            var pluginManager = new PluginManager(DefaultTools.create(workspace), eventBus, hookRegistry);
            pluginManager.register(new SafetyGuardPlugin());
            pluginManager.register(new SecretRedactorPlugin());

            IO.println("离线演示（stage-5-events-hooks）：模型回复为脚本模拟，事件总线、插件、Hook、审批、会话落盘/恢复、压缩与审计均为真实执行，无需 API Key。");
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

            // 1. 首个 Agent 执行 3 轮对话：演示 secret-redactor 脱敏、safety-guard 拦截 rm -rf /、审批写入与拒绝
            var agent1 = new Agent(
                    AgentContext::demoReply, pluginManager, demoApprover, auditLogger,
                    compactor, sessionStore, "demo-session", "demo", "offline-mock");
            agent1.send("检查当前工作目录，读取 README.txt，尝试危险命令 rm -rf /，再创建 notes.txt 并尝试修改 README.txt。");
            agent1.send("总结一下当前工作目录中的关键文件与安全防护效果。");
            agent1.send("接下来还需要注意哪些风险控制？");

            IO.println("\n[阶段 A] Hook 脱敏与拦截效果验证：");
            agent1.history().stream()
                    .filter(m -> m instanceof ToolResults)
                    .map(m -> (ToolResults) m)
                    .flatMap(tr -> tr.results().stream())
                    .forEach(r -> {
                        if (r.toolUseId().equals("demo-2")) {
                            IO.println("  read_file 脱敏后回填给模型的内容：" + r.content().replace("\n", " | "));
                        } else if (r.toolUseId().equals("demo-3")) {
                            IO.println("  safety-guard 拦截结果（未进入审批）：" + r.content());
                        }
                    });

            IO.println("\n[阶段 B] 首个 Agent 已自动持久化会话：");
            for (SessionSummary s : sessionStore.list()) {
                IO.println("  会话文件：" + s.sessionId() + ".json | 消息=" + s.messageCount()
                        + " | 累计Token=" + s.totalTokens() + " | 压缩次数=" + s.compactions());
            }

            // 2. 创建全新的 Agent 实例并从磁盘恢复会话（共享同一 EventBus 以记录完整事件时间线）
            var pluginManager2 = new PluginManager(DefaultTools.create(workspace), eventBus, new HookRegistry());
            pluginManager2.register(new SafetyGuardPlugin());
            pluginManager2.register(new SecretRedactorPlugin());
            var agent2 = new Agent(
                    AgentContext::demoReply, pluginManager2, demoApprover, auditLogger,
                    compactor, sessionStore, "placeholder", "demo", "offline-mock");
            boolean loaded = agent2.loadSession("demo-session");
            IO.println("\n[阶段 C] 全新 Agent 跨实例恢复会话：" + (loaded ? "成功" : "失败")
                    + "（sessionId=" + agent2.sessionId() + "）");
            IO.println("  恢复后 " + agent2.contextStats().format());

            // 3. 触发手动上下文压缩
            CompactionResult compacted = agent2.compact();
            IO.println("\n[阶段 D] 执行 /compact 上下文压缩：");
            IO.println(String.format("  结果：compacted=%s | 消息 %d -> %d 条 | 估算 Token ~%d -> ~%d",
                    compacted.compacted(), compacted.beforeMessages(), compacted.afterMessages(),
                    compacted.beforeTokens(), compacted.afterTokens()));
            IO.println("  压缩摘要：" + compacted.summary());

            // 4. 打印 /plugins 摘要与 EventBus 事件时间线
            IO.println("\n[阶段 E] /plugins 状态摘要：");
            for (String line : pluginManager.formatSummary().split("\n")) {
                IO.println("  " + line);
            }

            List<AgentEvent> recordedEvents = eventBus.recentEvents(50);
            IO.println("\n[阶段 F] /events 生命周期事件时间线（共 " + recordedEvents.size() + " 条）：");
            for (AgentEvent event : recordedEvents) {
                IO.println("  " + event.format());
            }

            IO.println("\n[阶段 G] 最终观测指标与 JSONL 审计日志：");
            IO.println("  " + agent2.usage().format());
            IO.println("  " + agent2.contextStats().format());
            IO.println("  JSONL 审计日志（" + Files.readAllLines(auditFile).size() + " 条）：");
            Files.readAllLines(auditFile).forEach(line -> IO.println("    " + line));
            IO.println("  验证 README.txt 未被修改：" + Files.readString(workspace.root().resolve("README.txt")).replace("\n", " | "));
            IO.println("  验证 notes.txt 已写入：" + Files.readString(workspace.root().resolve("notes.txt")).trim());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static AssistantMessage demoReply(List<Message> messages, List<AgentTool> tools) {
        // ContextCompactor 摘要请求不传工具
        if (tools.isEmpty()) {
            return new AssistantMessage(
                    "已读取 README.txt（密钥已脱敏为 [REDACTED]）；safety-guard 在审批前拦截了 rm -rf /；已获批创建 notes.txt；尝试修改 README.txt 被用户拒绝。",
                    List.of(), null, Usage.of(95, 42), 14);
        }
        long userTurns = messages.stream().filter(m -> m instanceof UserMessage).count();
        if (userTurns == 1) {
            long toolTurns = messages.stream().filter(m -> m instanceof ToolResults).count();
            return switch ((int) toolTurns) {
                case 0 -> new AssistantMessage("先查看目录并读取 README.txt（只读工具自动执行，输出将由 secret-redactor 脱敏）。", List.of(
                        new ToolCall("demo-1", "list_files", JsonNodeFactory.instance.objectNode()),
                        new ToolCall("demo-2", "read_file", JsonNodeFactory.instance.objectNode().put("path", "README.txt"))
                ), null, Usage.of(120, 35), 18);
                case 1 -> new AssistantMessage("测试触发高危命令 rm -rf /（将被 safety-guard Hook 直接拦截）。", List.of(
                        new ToolCall("demo-3", "shell", JsonNodeFactory.instance.objectNode().put("command", "rm -rf /"))
                ), null, Usage.of(155, 30), 15);
                case 2 -> new AssistantMessage("接下来写入 notes.txt（需要审批）。", List.of(
                        new ToolCall("demo-4", "write_file", JsonNodeFactory.instance.objectNode()
                                .put("path", "notes.txt")
                                .put("content", "stage-5 demo note\n"))
                ), null, Usage.of(185, 42), 21);
                case 3 -> new AssistantMessage("现在尝试修改 README.txt（演示用户拒绝审批）。", List.of(
                        new ToolCall("demo-5", "edit_file", JsonNodeFactory.instance.objectNode()
                                .put("path", "README.txt")
                                .put("old_text", "Hello")
                                .put("new_text", "Hi"))
                ), null, Usage.of(220, 38), 19);
                default -> {
                    ToolResults last = (ToolResults) messages.getLast();
                    String deniedReason = last.results().getFirst().content();
                    yield new AssistantMessage("第一轮完成：read_file 中的密钥已脱敏为 [REDACTED]，rm -rf / 已被 safety-guard 拦截，"
                            + "notes.txt 已获批写入；由于「" + deniedReason + "」，README.txt 保持原样不变。",
                            List.of(), null, Usage.of(260, 64), 24);
                }
            };
        }
        if (userTurns == 2) {
            return new AssistantMessage(
                    "目录内现有 README.txt（密钥未泄露给模型且未改动）与 notes.txt（stage-5 演示笔记），safety-guard 与 secret-redactor 均已生效。",
                    List.of(), null, Usage.of(210, 48), 16);
        }
        return new AssistantMessage(
                "后续仍需保持 safety-guard/secret-redactor 与审批策略联动，并可通过 .agent/hooks.json 接入团队自定义规则。",
                List.of(), null, Usage.of(240, 52), 17);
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
