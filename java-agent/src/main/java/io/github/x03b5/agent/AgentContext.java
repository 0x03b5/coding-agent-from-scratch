package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.hooks.ShellHookLoader;
import io.github.x03b5.agent.mcp.McpConfigLoader;
import io.github.x03b5.agent.mcp.McpDemoServer;
import io.github.x03b5.agent.mcp.McpManager;
import io.github.x03b5.agent.plugins.ConsoleTracerPlugin;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.plugins.SafetyGuardPlugin;
import io.github.x03b5.agent.plugins.SecretRedactorPlugin;
import io.github.x03b5.agent.subagent.SubAgentPlugin;
import io.github.x03b5.agent.subagent.SubAgentRunner;
import io.github.x03b5.agent.subagent.TaskScheduler;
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
            boolean help,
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
            Path mcpConfigPath,
            int maxConcurrency,
            List<String> positional) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            runOfflineDemo();
            return;
        }
        CliOptions options = parseArgs(args);
        if (options.help()) {
            printHelp();
            return;
        }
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

        Optional<McpConfigLoader.LoadResult> mcpConfigLoaded = options.mcpConfigPath() != null
                ? Optional.of(McpConfigLoader.load(options.mcpConfigPath()))
                : McpConfigLoader.loadDefaultIfPresent(workspace.root());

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

        var subAgentRunner = new SubAgentRunner(client, workspace, approver, auditLogger, eventBus, hookRegistry);
        var taskScheduler = new TaskScheduler(subAgentRunner, options.maxConcurrency());
        pluginManager.register(new SubAgentPlugin(taskScheduler));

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

        try (var mcpManager = new McpManager()) {
            if (mcpConfigLoaded.isPresent()) {
                mcpManager.connectAll(mcpConfigLoaded.get().servers(), workspace.root(), pluginManager);
            }

            var agent = new Agent(
                    client, pluginManager, approver, auditLogger, compactor, sessionStore, initialSessionId, protocol, resolvedModel);
            subAgentRunner.setUsageCallback(agent::recordExternalUsage);
            subAgentRunner.setParentSessionIdSupplier(agent::sessionId);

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
                    + ", mcpServers=" + mcpManager.connectedServerCount() + "/" + mcpManager.listServers().size()
                    + ", mcpTools=" + mcpManager.listTools().size()
                    + ", maxConcurrency=" + taskScheduler.maxConcurrency()
                    + shellHooksLoaded.map(r -> ", shellHooks=" + r.source() + "(" + r.totalCount() + ")").orElse(""));
            if (resumed) {
                IO.println("已恢复历史会话：" + agent.contextStats().format() + " | " + agent.usage().format());
            }
            IO.println("SDK 配置：timeout=" + options.timeout().toSeconds() + "s, maxRetries=" + options.maxRetries()
                    + (options.auditLogPath() == null ? "" : ", auditLog=" + options.auditLogPath().toAbsolutePath().normalize()));
            if (options.autoApprove()) {
                IO.println("注意：已启用 --auto-approve，写入与 Shell 工具将自动放行（safety-guard 插件仍会拦截高危操作）。");
            }
            IO.println("多轮对话（" + protocol + "），命令：/usage /compact /sessions /save /load <id> /plugins /events /mcp /tasks /reset /exit");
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
                if (input.equals("/mcp")) {
                    mcpConfigLoaded.ifPresent(r -> IO.println("MCP 配置文件：" + r.source()));
                    IO.println(mcpManager.formatSummary());
                    continue;
                }
                if (input.equals("/tasks") || input.startsWith("/tasks ")) {
                    int limit = TaskScheduler.DEFAULT_HISTORY_SIZE;
                    String arg = input.length() > 6 ? input.substring(6).trim() : "";
                    if (!arg.isEmpty()) {
                        try {
                            limit = parsePositiveInt(arg, "/tasks");
                        } catch (IllegalArgumentException e) {
                            IO.println("用法：/tasks [条数]");
                            continue;
                        }
                    }
                    IO.println(taskScheduler.formatHistory(limit));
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
    }

    static void printHelp() {
        IO.println("""
                Java Coding Agent (stage-6-mcp-subagent)

                用法：
                  mvn -q compile exec:java                              # 运行 Stage 6 离线演示（无需 API Key）
                  mvn -q compile exec:java -Dexec.args="[选项] [协议] [问题]"

                核心选项：
                  -h, --help                     打印本帮助信息
                  --local                        连接本地兼容模型服务（默认 Splash http://127.0.0.1:18354/v1，模型 local/qwen4）
                  --base-url <url>               自定义接口地址（优先级高于环境变量）
                  --model <name>                 自定义模型名称（优先级高于环境变量）
                  --interactive                  即使传入了初始问题也继续进入交互式 REPL
                  --no-stream                    禁用流式输出
                  --workspace <dir>              指定工作目录沙箱（默认当前目录 .）
                  --auto-approve                 自动允许写入/Shell/非只读 MCP 工具（safety-guard Hook 仍生效）
                  --audit-log <file>             将工具审计事件写入指定 JSONL 文件
                  --timeout <seconds>            SDK 请求超时秒数（默认 120）
                  --max-retries <n>              SDK 最大重试次数（默认 3）
                  --session <id>                 指定或恢复会话 ID
                  --session-dir <dir>            会话文件目录（默认 <workspace>/.agent/sessions）
                  --resume                       自动恢复最近一次保存的会话
                  --max-context-tokens <n>       上下文 Token 预算上限（默认 32000）
                  --hooks <file>                 显式加载 Shell Hook 配置（默认自动探测 .agent/hooks.json）
                  --trace-events                 启用 console-tracer 插件向 stderr 输出实时事件
                  --no-default-plugins           禁用默认安全插件（safety-guard 与 secret-redactor）
                  --mcp-config <file>            显式加载 MCP 配置文件（默认自动探测 .agent/mcp.json）
                  --max-concurrency <n>          子代理并发调度上限（1~5，默认 3）

                REPL 命令：
                  /mcp /tasks [n] /plugins /events [n] /usage /compact /sessions /save /load <id> /reset /exit""");
    }

    static CliOptions parseArgs(String[] args) {
        boolean help = false;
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
        Path mcpConfigPath = null;
        int maxConcurrency = TaskScheduler.DEFAULT_MAX_CONCURRENCY;
        var positional = new ArrayList<String>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> help = true;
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
                case "--mcp-config" -> mcpConfigPath = Path.of(requireFlagValue(args, ++i, "--mcp-config"));
                case "--max-concurrency" -> maxConcurrency = parseConcurrency(
                        requireFlagValue(args, ++i, "--max-concurrency"));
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
                    } else if (arg.startsWith("--mcp-config=")) {
                        mcpConfigPath = Path.of(requireInlineValue(arg, "--mcp-config="));
                    } else if (arg.startsWith("--max-concurrency=")) {
                        maxConcurrency = parseConcurrency(requireInlineValue(arg, "--max-concurrency="));
                    } else {
                        positional.add(arg);
                    }
                }
            }
        }
        return new CliOptions(
                help,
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
                mcpConfigPath,
                maxConcurrency,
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

    private static int parseConcurrency(String raw) {
        int value = parsePositiveInt(raw, "--max-concurrency");
        if (value > TaskScheduler.MAX_ALLOWED_CONCURRENCY) {
            throw new IllegalArgumentException(
                    "--max-concurrency 不能超过 " + TaskScheduler.MAX_ALLOWED_CONCURRENCY + "：" + value);
        }
        return value;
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
     * 离线演示（stage-6-mcp-subagent）：在临时目录内完整演练
     * 真实 stdio MCP Server 握手与工具调用（mcp__demo__word_count）→
     * secret-redactor 脱敏 + safety-guard 拦截 rm -rf / →
     * run_parallel_tasks 有界并发调度 2 个只读子代理并汇总 Token 到父级 /usage →
     * 输出 /mcp、/tasks、/plugins、/usage 与含 subagent_start/subagent_end 的事件时间线，最后自动关闭 MCP 进程。
     */
    private static void runOfflineDemo() throws IOException, InterruptedException {
        Path tempDir = Files.createTempDirectory("java-agent-stage-6-demo-");
        try {
            Files.writeString(tempDir.resolve("README.txt"),
                    "Hello from stage-6-mcp-subagent demo!\nDEMO_API_KEY=sk-demo-9876543210abcdef\n",
                    StandardCharsets.UTF_8);
            Files.createDirectories(tempDir.resolve("src"));
            Files.writeString(tempDir.resolve("src/App.java"),
                    "public class App {\n    public static void main(String[] args) {\n        System.out.println(\"stage-6 ready\");\n    }\n}\n",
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

            ToolApprover demoApprover = request -> {
                ApprovalDecision decision = switch (request.toolName()) {
                    case "write_file" -> ApprovalDecision.ALLOW_ONCE;
                    default -> ApprovalDecision.DENY;
                };
                IO.println("[审批演示] [" + request.risk() + "] " + request.toolName()
                        + " -> " + request.summary() + " => " + decision);
                return decision;
            };

            LlmClient demoClient = AgentContext::demoReply;
            var subAgentRunner = new SubAgentRunner(demoClient, workspace, demoApprover, auditLogger, eventBus, hookRegistry);
            var taskScheduler = new TaskScheduler(subAgentRunner, 2);
            pluginManager.register(new SubAgentPlugin(taskScheduler));

            IO.println("离线演示（stage-6-mcp-subagent）：模型回复为脚本模拟，MCP stdio 进程通信、虚拟线程子代理并发调度、事件总线、插件、Hook、审批与审计均为真实执行，无需 API Key。");
            IO.println("临时工作目录：" + workspace.root());

            try (var mcpManager = new McpManager()) {
                // 1. 启动零外部依赖的本地 Java MCP Server 并完成真实 stdio JSON-RPC 2.0 握手与工具注册
                mcpManager.connectServer(McpDemoServer.serverConfig("demo", false, 15), workspace.root(), pluginManager);

                var agent = new Agent(
                        demoClient, pluginManager, demoApprover, auditLogger,
                        compactor, sessionStore, "demo-stage6", "demo", "offline-mock");
                subAgentRunner.setUsageCallback(agent::recordExternalUsage);
                subAgentRunner.setParentSessionIdSupplier(agent::sessionId);

                List<Message> history = agent.send(
                        "读取 README.txt，使用 MCP 工具统计文本词数，测试 safety-guard 拦截危险命令，并并发委派 2 个只读子代理检查文档与代码。");

                IO.println("\n[阶段 A] 父代理最终总结：");
                IO.println("  " + ((AssistantMessage) history.getLast()).message());

                IO.println("\n[阶段 B] /mcp 已连接服务器与发现的 MCP 工具：");
                for (String line : mcpManager.formatSummary().split("\n")) {
                    IO.println("  " + line);
                }

                IO.println("\n[阶段 C] /tasks 子代理并发任务历史：");
                for (String line : taskScheduler.formatHistory(10).split("\n")) {
                    IO.println("  " + line);
                }

                IO.println("\n[阶段 D] /plugins 插件、工具与 Hook 状态摘要：");
                for (String line : pluginManager.formatSummary().split("\n")) {
                    IO.println("  " + line);
                }

                IO.println("\n[阶段 E] /usage 汇总统计（已包含子代理 Token Roll-up）：");
                IO.println("  " + agent.usage().format());
                IO.println("  " + agent.contextStats().format());

                List<AgentEvent> recordedEvents = eventBus.recentEvents(50);
                IO.println("\n[阶段 F] /events 生命周期事件时间线（共 " + recordedEvents.size() + " 条，含 subagent_start / subagent_end）：");
                for (AgentEvent event : recordedEvents) {
                    IO.println("  " + event.format());
                }

                IO.println("\n[阶段 G] JSONL 审计日志（" + Files.readAllLines(auditFile).size() + " 条）：");
                Files.readAllLines(auditFile).forEach(line -> IO.println("    " + line));
            }
            IO.println("\n[清理完成] MCP 子进程已安全关闭，临时工作目录即将清理。");
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static AssistantMessage demoReply(List<Message> messages, List<AgentTool> tools) {
        // ContextCompactor 摘要请求不传工具
        if (tools.isEmpty()) {
            return new AssistantMessage("stage-6 演示摘要。", List.of(), null, Usage.of(80, 30), 10);
        }

        boolean isChildSubAgent = tools.stream().noneMatch(t -> "run_parallel_tasks".equals(t.name()));
        if (isChildSubAgent) {
            String userPrompt = messages.stream()
                    .filter(m -> m instanceof UserMessage)
                    .map(m -> ((UserMessage) m).message())
                    .findFirst()
                    .orElse("");
            long childToolTurns = messages.stream().filter(m -> m instanceof ToolResults).count();
            if (userPrompt.contains("App.java")) {
                if (childToolTurns == 0) {
                    return new AssistantMessage("审查 src/App.java。", List.of(
                            new ToolCall("sub-code-1", "read_file", JsonNodeFactory.instance.objectNode().put("path", "src/App.java"))
                    ), null, Usage.of(48, 20), 12);
                }
                return new AssistantMessage("代码审查结论：src/App.java 结构清晰，仅输出 stage-6 ready，无安全风险。",
                        List.of(), null, Usage.of(65, 32), 14);
            } else {
                if (childToolTurns == 0) {
                    return new AssistantMessage("调研 README.txt。", List.of(
                            new ToolCall("sub-doc-1", "read_file", JsonNodeFactory.instance.objectNode().put("path", "README.txt"))
                    ), null, Usage.of(45, 18), 11);
                }
                return new AssistantMessage("文档调研结论：README.txt 记录了 stage-6-mcp-subagent 演示说明，且其中密钥已由 secret-redactor 脱敏。",
                        List.of(), null, Usage.of(60, 28), 13);
            }
        }

        long toolTurns = messages.stream().filter(m -> m instanceof ToolResults).count();
        return switch ((int) toolTurns) {
            case 0 -> new AssistantMessage("先读取 README.txt、调用真实 MCP 工具 mcp__demo__word_count，并验证 safety-guard 拦截。", List.of(
                    new ToolCall("demo-1", "read_file", JsonNodeFactory.instance.objectNode().put("path", "README.txt")),
                    new ToolCall("demo-2", "mcp__demo__word_count", JsonNodeFactory.instance.objectNode()
                            .put("text", "Java 25 MCP stdio client and virtual thread subagent scheduler")),
                    new ToolCall("demo-3", "shell", JsonNodeFactory.instance.objectNode().put("command", "rm -rf /"))
            ), null, Usage.of(130, 40), 18);
            case 1 -> {
                ArrayNode tasks = JsonNodeFactory.instance.arrayNode();
                ObjectNode t1 = JsonNodeFactory.instance.objectNode();
                t1.put("id", "t-docs");
                t1.put("role", "research");
                t1.put("task", "读取并总结 README.txt 的要点");
                tasks.add(t1);

                ObjectNode t2 = JsonNodeFactory.instance.objectNode();
                t2.put("id", "t-code");
                t2.put("role", "reviewer");
                t2.put("task", "审查 src/App.java 的实现质量与安全性");
                tasks.add(t2);

                ObjectNode parallelInput = JsonNodeFactory.instance.objectNode();
                parallelInput.set("tasks", tasks);
                parallelInput.put("max_concurrency", 2);

                yield new AssistantMessage("现在通过 run_parallel_tasks 并发委派 2 个只读子代理（research + reviewer）。", List.of(
                        new ToolCall("demo-4", "run_parallel_tasks", parallelInput)
                ), null, Usage.of(190, 55), 22);
            }
            default -> {
                String mcpResult = messages.stream()
                        .filter(m -> m instanceof ToolResults)
                        .map(m -> (ToolResults) m)
                        .flatMap(tr -> tr.results().stream())
                        .filter(r -> "demo-2".equals(r.toolUseId()))
                        .map(ToolResult::content)
                        .findFirst()
                        .orElse("");
                yield new AssistantMessage(
                        "Stage 6 演练完成：1) 真实 stdio MCP 工具 mcp__demo__word_count 返回「" + mcpResult
                                + "」；2) secret-redactor 已脱敏 README.txt 中的密钥，safety-guard 已在审批前拦截 rm -rf /；"
                                + "3) run_parallel_tasks 并发完成 t-docs 与 t-code 两项只读子代理任务，且子代理 Token 已自动汇总至父级 /usage。",
                        List.of(), null, Usage.of(260, 72), 25);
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
