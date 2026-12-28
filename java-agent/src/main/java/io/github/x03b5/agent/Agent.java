package io.github.x03b5.agent;

import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.plugins.AgentPlugin;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

// 一个 Agent 实例对应一个串行、内存中的对话，可选绑定 SessionStore、ContextCompactor 与 PluginManager/EventBus/HookRegistry。
public class Agent {
    private static final Message SYSTEM = new Message.SystemMessage("""
            你是一个编程助手，可以使用工作目录内的文件与 Shell 工具完成任务：
            - 只读工具（runtime_version、list_files、read_file）会自动执行；
            - 写入与命令工具（write_file、edit_file、shell）需要用户审批后才会执行；
            - 所有文件操作均限制在当前工作目录内，禁止访问目录外路径。
            请优先阅读相关文件再修改；若某次工具调用被用户拒绝或被安全策略拦截，请尊重该结果并调整方案或说明情况。""");

    private final LlmClient client;
    private final PluginManager pluginManager;
    private final AgentLoop loop;
    private final ContextCompactor compactor;
    private final SessionStore sessionStore;
    private final String protocol;
    private final String model;
    private final Message systemMessage;

    private final Object usageLock = new Object();
    private String sessionId;
    private String createdAt;
    private List<Message> history;
    private SessionUsage sessionUsage = SessionUsage.ZERO;
    private SessionUsage externalUsageDelta = SessionUsage.ZERO;
    private int compactions = 0;

    public Agent(LlmClient client, List<AgentTool> tools) {
        this(client, tools, ToolApprover.DENY_ALL, AuditLogger.NOOP);
    }

    public Agent(LlmClient client, List<AgentTool> tools, ToolApprover approver) {
        this(client, tools, approver, AuditLogger.NOOP);
    }

    public Agent(LlmClient client, List<AgentTool> tools, ToolApprover approver, AuditLogger auditLogger) {
        this(client, tools, approver, auditLogger, new ContextCompactor(), null, null, "unknown", "unknown");
    }

    public Agent(
            LlmClient client,
            List<AgentTool> tools,
            ToolApprover approver,
            AuditLogger auditLogger,
            ContextCompactor compactor) {
        this(client, tools, approver, auditLogger, compactor, null, null, "unknown", "unknown");
    }

    public Agent(
            LlmClient client,
            List<AgentTool> tools,
            ToolApprover approver,
            AuditLogger auditLogger,
            ContextCompactor compactor,
            SessionStore sessionStore,
            String sessionId,
            String protocol,
            String model) {
        this(client, new PluginManager(tools), approver, auditLogger, compactor, sessionStore, sessionId, protocol, model);
    }

    public Agent(
            LlmClient client,
            PluginManager pluginManager,
            ToolApprover approver,
            AuditLogger auditLogger,
            ContextCompactor compactor,
            SessionStore sessionStore,
            String sessionId,
            String protocol,
            String model) {
        this(client, pluginManager, approver, auditLogger, compactor, sessionStore, sessionId, protocol, model,
                null, AgentLoop.MAX_STEPS);
    }

    public Agent(
            LlmClient client,
            PluginManager pluginManager,
            ToolApprover approver,
            AuditLogger auditLogger,
            ContextCompactor compactor,
            SessionStore sessionStore,
            String sessionId,
            String protocol,
            String model,
            String systemPrompt,
            int maxSteps) {
        this.client = Objects.requireNonNull(client, "client 不能为空");
        this.pluginManager = pluginManager == null ? new PluginManager(List.of()) : pluginManager;
        this.loop = new AgentLoop(client, this.pluginManager, approver, auditLogger, maxSteps);
        this.compactor = compactor == null ? new ContextCompactor() : compactor;
        this.sessionStore = sessionStore;
        this.sessionId = (sessionId == null || sessionId.isBlank())
                ? SessionStore.generateSessionId()
                : SessionStore.validateSessionId(sessionId);
        this.protocol = (protocol == null || protocol.isBlank()) ? "unknown" : protocol;
        this.model = (model == null || model.isBlank()) ? "unknown" : model;
        this.systemMessage = (systemPrompt == null || systemPrompt.isBlank())
                ? SYSTEM
                : new Message.SystemMessage(systemPrompt);
        this.history = List.of(this.systemMessage);
        this.createdAt = Instant.now().toString();
    }

    public void registerPlugin(AgentPlugin plugin) {
        pluginManager.register(plugin);
    }

    public EventBus eventBus() {
        return pluginManager.eventBus();
    }

    public HookRegistry hookRegistry() {
        return pluginManager.hookRegistry();
    }

    public PluginManager pluginManager() {
        return pluginManager;
    }

    public List<Message> send(String input) throws IOException, InterruptedException {
        return send(input, null, () -> false);
    }

    // 传入 onText 时使用流式请求，每收到一段可见文本就回调一次。
    public List<Message> send(String input, Consumer<String> onText) throws IOException, InterruptedException {
        return send(input, onText, () -> false);
    }

    // 支持流式回调与协作式取消：一旦 isCancelled 返回 true 或当前线程被中断，立即中止并回滚未提交状态。
    public List<Message> send(String input, Consumer<String> onText, BooleanSupplier isCancelled)
            throws IOException, InterruptedException {
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("请输入问题");
        }
        BooleanSupplier cancelCheck = isCancelled == null ? () -> false : isCancelled;
        // 整轮成功才提交，避免中断后下一次请求带上孤立的工具调用或半截回答，也不污染磁盘会话文件。
        List<Message> pending = new ArrayList<>(history);
        pending.add(new Message.UserMessage(input));
        SessionUsage pendingUsage;
        synchronized (usageLock) {
            pendingUsage = sessionUsage;
        }
        int pendingCompactions = compactions;

        EventBus eventBus = pluginManager.eventBus();
        Map<String, Object> startData = new LinkedHashMap<>();
        startData.put("inputLength", input.length());
        startData.put("messageCount", pending.size());
        eventBus.emit(AgentEvent.of(AgentEvent.TURN_START, sessionId, 0, startData));

        try {
            AgentLoop.checkCancelled(cancelCheck);
            if (compactor.shouldAutoCompact(pending)) {
                ContextCompactor.CompactionOutcome outcome = compactor.compact(pending, client);
                AgentLoop.checkCancelled(cancelCheck);
                if (outcome.result().compacted()) {
                    pending = new ArrayList<>(outcome.messages());
                    pendingCompactions++;
                    if (outcome.summaryUsage() != null) {
                        pendingUsage = pendingUsage.record(outcome.summaryUsage(), outcome.summaryDurationMs());
                    }
                    emitCompaction(eventBus, "auto", outcome.result());
                }
            }

            SessionUsage updatedUsage = loop.run(pending, onText, pendingUsage, sessionId, cancelCheck);
            AgentLoop.checkCancelled(cancelCheck);
            List<Message> committedHistory = List.copyOf(pending);
            SessionUsage committedUsage;
            synchronized (usageLock) {
                // 合并本轮期间子代理等外部并发调用上报的 Token 用量，并清空增量，避免重复累计或覆盖丢失。
                committedUsage = updatedUsage.merge(externalUsageDelta);
                if (sessionStore != null) {
                    sessionStore.save(buildRecord(committedHistory, committedUsage, pendingCompactions));
                }
                sessionUsage = committedUsage;
                externalUsageDelta = SessionUsage.ZERO;
            }
            history = committedHistory;
            compactions = pendingCompactions;

            Map<String, Object> endData = new LinkedHashMap<>();
            endData.put("error", false);
            endData.put("messageCount", committedHistory.size());
            endData.put("totalTokens", committedUsage.totalTokens());
            endData.put("compactions", pendingCompactions);
            eventBus.emit(AgentEvent.of(AgentEvent.TURN_END, sessionId, 0, endData));
            return history;
        } catch (TurnCancelledException e) {
            Map<String, Object> endData = new LinkedHashMap<>();
            endData.put("error", false);
            endData.put("cancelled", true);
            endData.put("errorMessage", e.getMessage());
            eventBus.emit(AgentEvent.of(AgentEvent.TURN_END, sessionId, 0, endData));
            throw e;
        } catch (InterruptedException e) {
            if (cancelCheck.getAsBoolean()) {
                Map<String, Object> endData = new LinkedHashMap<>();
                endData.put("error", false);
                endData.put("cancelled", true);
                endData.put("errorMessage", "当前轮次已取消");
                eventBus.emit(AgentEvent.of(AgentEvent.TURN_END, sessionId, 0, endData));
                throw new TurnCancelledException("当前轮次已取消", e);
            }
            Map<String, Object> endData = new LinkedHashMap<>();
            endData.put("error", true);
            endData.put("errorMessage", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            eventBus.emit(AgentEvent.of(AgentEvent.TURN_END, sessionId, 0, endData));
            throw e;
        } catch (IOException | RuntimeException e) {
            Map<String, Object> endData = new LinkedHashMap<>();
            endData.put("error", true);
            endData.put("errorMessage", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            eventBus.emit(AgentEvent.of(AgentEvent.TURN_END, sessionId, 0, endData));
            throw e;
        }
    }

    public CompactionResult compact() throws IOException, InterruptedException {
        ContextCompactor.CompactionOutcome outcome = compactor.compact(history, client);
        if (!outcome.result().compacted()) {
            return outcome.result();
        }
        List<Message> nextHistory = List.copyOf(outcome.messages());
        int nextCompactions = compactions + 1;
        synchronized (usageLock) {
            SessionUsage baseUsage = sessionUsage.merge(externalUsageDelta);
            SessionUsage nextUsage = outcome.summaryUsage() != null
                    ? baseUsage.record(outcome.summaryUsage(), outcome.summaryDurationMs())
                    : baseUsage;
            if (sessionStore != null) {
                sessionStore.save(buildRecord(nextHistory, nextUsage, nextCompactions));
            }
            sessionUsage = nextUsage;
            externalUsageDelta = SessionUsage.ZERO;
        }
        history = nextHistory;
        compactions = nextCompactions;
        emitCompaction(pluginManager.eventBus(), "manual", outcome.result());
        return outcome.result();
    }

    public Path saveSession() throws IOException {
        if (sessionStore == null) {
            throw new IllegalStateException("当前 Agent 未绑定 SessionStore");
        }
        return sessionStore.save(toSessionRecord());
    }

    public boolean loadSession(String targetSessionId) throws IOException {
        if (sessionStore == null) {
            throw new IllegalStateException("当前 Agent 未绑定 SessionStore");
        }
        Optional<SessionRecord> loaded = sessionStore.load(targetSessionId);
        if (loaded.isEmpty()) {
            return false;
        }
        restore(loaded.get());
        return true;
    }

    public void restore(SessionRecord record) {
        Objects.requireNonNull(record, "record 不能为空");
        this.sessionId = SessionStore.validateSessionId(record.sessionId());
        this.createdAt = (record.createdAt() == null || record.createdAt().isBlank())
                ? Instant.now().toString()
                : record.createdAt();
        this.history = record.messages().isEmpty() ? List.of(systemMessage) : List.copyOf(record.messages());
        synchronized (usageLock) {
            this.sessionUsage = record.usage() == null ? SessionUsage.ZERO : record.usage();
            this.externalUsageDelta = SessionUsage.ZERO;
        }
        this.compactions = Math.max(0, record.compactions());
        // 切换或恢复会话时清空本会话工具授权，避免跨会话沿用高风险工具放行权限。
        loop.clearSessionApprovals();
    }

    /**
     * 线程安全地汇总来自外部（如子代理 {@code SubAgentRunner}）的 Token 与耗时统计，
     * 使其纳入当前父 Agent 的 {@code /usage} 与持久化会话统计。
     */
    public void recordExternalUsage(Usage usage, long durationMs) {
        if (usage == null && durationMs <= 0) {
            return;
        }
        synchronized (usageLock) {
            externalUsageDelta = externalUsageDelta.record(usage, durationMs);
        }
    }

    /**
     * 线程安全地汇总外部完整 {@link SessionUsage}（保留子代理实际请求次数、Token 与耗时）。
     */
    public void recordExternalUsage(SessionUsage childUsage) {
        if (childUsage == null || childUsage.equals(SessionUsage.ZERO)) {
            return;
        }
        synchronized (usageLock) {
            externalUsageDelta = externalUsageDelta.merge(childUsage);
        }
    }

    public SessionRecord toSessionRecord() {
        return buildRecord(history, usage(), compactions);
    }

    public SessionUsage usage() {
        synchronized (usageLock) {
            return sessionUsage.merge(externalUsageDelta);
        }
    }

    public ContextStats contextStats() {
        return compactor.stats(history, compactions);
    }

    public List<Message> history() {
        return history;
    }

    public String sessionId() {
        return sessionId;
    }

    public int compactions() {
        return compactions;
    }

    public void reset() {
        history = List.of(systemMessage);
        synchronized (usageLock) {
            sessionUsage = SessionUsage.ZERO;
            externalUsageDelta = SessionUsage.ZERO;
        }
        compactions = 0;
        createdAt = Instant.now().toString();
        loop.clearSessionApprovals();
    }

    private void emitCompaction(EventBus eventBus, String trigger, CompactionResult result) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("trigger", trigger);
        data.put("beforeMessages", result.beforeMessages());
        data.put("afterMessages", result.afterMessages());
        data.put("beforeTokens", result.beforeTokens());
        data.put("afterTokens", result.afterTokens());
        eventBus.emit(AgentEvent.of(AgentEvent.COMPACTION, sessionId, 0, data));
    }

    private SessionRecord buildRecord(List<Message> messages, SessionUsage usage, int compactionCount) {
        return new SessionRecord(
                SessionRecord.CURRENT_VERSION,
                sessionId,
                protocol,
                model,
                createdAt,
                Instant.now().toString(),
                messages,
                usage,
                compactionCount);
    }
}
