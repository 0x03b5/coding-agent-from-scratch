package io.github.x03b5.agent;

import io.github.x03b5.agent.tools.AgentTool;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

// 一个 Agent 实例对应一个串行、内存中的对话，可选绑定 SessionStore 与 ContextCompactor。
public class Agent {
    private static final Message SYSTEM = new Message.SystemMessage("""
            你是一个编程助手，可以使用工作目录内的文件与 Shell 工具完成任务：
            - 只读工具（runtime_version、list_files、read_file）会自动执行；
            - 写入与命令工具（write_file、edit_file、shell）需要用户审批后才会执行；
            - 所有文件操作均限制在当前工作目录内，禁止访问目录外路径。
            请优先阅读相关文件再修改；若某次工具调用被用户拒绝，请尊重用户的决定并调整方案或说明情况。""");

    private final LlmClient client;
    private final AgentLoop loop;
    private final ContextCompactor compactor;
    private final SessionStore sessionStore;
    private final String protocol;
    private final String model;

    private String sessionId;
    private String createdAt;
    private List<Message> history = List.of(SYSTEM);
    private SessionUsage sessionUsage = SessionUsage.ZERO;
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
        this.client = Objects.requireNonNull(client, "client 不能为空");
        this.loop = new AgentLoop(client, tools, approver, auditLogger);
        this.compactor = compactor == null ? new ContextCompactor() : compactor;
        this.sessionStore = sessionStore;
        this.sessionId = (sessionId == null || sessionId.isBlank())
                ? SessionStore.generateSessionId()
                : SessionStore.validateSessionId(sessionId);
        this.protocol = (protocol == null || protocol.isBlank()) ? "unknown" : protocol;
        this.model = (model == null || model.isBlank()) ? "unknown" : model;
        this.createdAt = Instant.now().toString();
    }

    public List<Message> send(String input) throws IOException, InterruptedException {
        return send(input, null);
    }

    // 传入 onText 时使用流式请求，每收到一段可见文本就回调一次。
    public List<Message> send(String input, Consumer<String> onText) throws IOException, InterruptedException {
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("请输入问题");
        }
        // 整轮成功才提交，避免中断后下一次请求带上孤立的工具调用或半截回答，也不污染磁盘会话文件。
        List<Message> pending = new ArrayList<>(history);
        pending.add(new Message.UserMessage(input));
        SessionUsage pendingUsage = sessionUsage;
        int pendingCompactions = compactions;

        if (compactor.shouldAutoCompact(pending)) {
            ContextCompactor.CompactionOutcome outcome = compactor.compact(pending, client);
            if (outcome.result().compacted()) {
                pending = new ArrayList<>(outcome.messages());
                pendingCompactions++;
                if (outcome.summaryUsage() != null) {
                    pendingUsage = pendingUsage.record(outcome.summaryUsage(), outcome.summaryDurationMs());
                }
            }
        }

        SessionUsage updatedUsage = loop.run(pending, onText, pendingUsage);
        List<Message> committedHistory = List.copyOf(pending);
        if (sessionStore != null) {
            sessionStore.save(buildRecord(committedHistory, updatedUsage, pendingCompactions));
        }
        history = committedHistory;
        sessionUsage = updatedUsage;
        compactions = pendingCompactions;
        return history;
    }

    public CompactionResult compact() throws IOException, InterruptedException {
        ContextCompactor.CompactionOutcome outcome = compactor.compact(history, client);
        if (!outcome.result().compacted()) {
            return outcome.result();
        }
        List<Message> nextHistory = List.copyOf(outcome.messages());
        SessionUsage nextUsage = outcome.summaryUsage() != null
                ? sessionUsage.record(outcome.summaryUsage(), outcome.summaryDurationMs())
                : sessionUsage;
        int nextCompactions = compactions + 1;
        if (sessionStore != null) {
            sessionStore.save(buildRecord(nextHistory, nextUsage, nextCompactions));
        }
        history = nextHistory;
        sessionUsage = nextUsage;
        compactions = nextCompactions;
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
        this.history = record.messages().isEmpty() ? List.of(SYSTEM) : List.copyOf(record.messages());
        this.sessionUsage = record.usage() == null ? SessionUsage.ZERO : record.usage();
        this.compactions = Math.max(0, record.compactions());
        // 切换或恢复会话时清空本会话工具授权，避免跨会话沿用高风险工具放行权限。
        loop.clearSessionApprovals();
    }

    public SessionRecord toSessionRecord() {
        return buildRecord(history, sessionUsage, compactions);
    }

    public SessionUsage usage() {
        return sessionUsage;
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
        history = List.of(SYSTEM);
        sessionUsage = SessionUsage.ZERO;
        compactions = 0;
        createdAt = Instant.now().toString();
        loop.clearSessionApprovals();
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
