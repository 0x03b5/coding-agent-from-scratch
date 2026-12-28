package io.github.x03b5.agent.subagent;

import io.github.x03b5.agent.Agent;
import io.github.x03b5.agent.AuditLogger;
import io.github.x03b5.agent.ContextCompactor;
import io.github.x03b5.agent.LlmClient;
import io.github.x03b5.agent.Message;
import io.github.x03b5.agent.Message.AssistantMessage;
import io.github.x03b5.agent.SessionUsage;
import io.github.x03b5.agent.ToolApprover;
import io.github.x03b5.agent.Usage;
import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.DefaultTools;
import io.github.x03b5.agent.tools.Workspace;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * 隔离的子代理执行器：
 * <ul>
 *   <li>每次任务创建独立的子 {@link Agent}（全新对话历史、按角色定制的系统提示、受限 {@code maxSteps}）；</li>
 *   <li>共享父级的 {@link EventBus}、{@link HookRegistry}（继承 {@code safety-guard}/{@code secret-redactor}）与 {@link AuditLogger}；</li>
 *   <li>严格执行递归深度守卫：子代理永远不会获得 {@code delegate_task} 或 {@code run_parallel_tasks} 工具；</li>
 *   <li>默认只读（{@code allowWrite=false} 仅暴露只读工具）；允许写入时仍强制经过父级 {@link ToolApprover}（默认 fail-closed）；</li>
 *   <li>执行前后发布 {@code subagent_start}/{@code subagent_end} 事件，并将子代理消耗的 Token 线程安全地汇总回父级 {@code /usage}。</li>
 * </ul>
 */
public final class SubAgentRunner {
    private static final Set<String> FORBIDDEN_CHILD_TOOLS = Set.of(
            DelegateTaskTool.TOOL_NAME,
            RunParallelTasksTool.TOOL_NAME
    );

    public record RunOutcome(SubAgentResult result, TaskRecord record) {
    }

    private final LlmClient client;
    private final Workspace workspace;
    private final ToolApprover parentApprover;
    private final AuditLogger auditLogger;
    private final EventBus eventBus;
    private final HookRegistry hookRegistry;
    private volatile BiConsumer<Usage, Long> usageCallback;
    private volatile Supplier<String> parentSessionIdSupplier = () -> "";

    public SubAgentRunner(
            LlmClient client,
            Workspace workspace,
            ToolApprover parentApprover,
            AuditLogger auditLogger,
            EventBus eventBus,
            HookRegistry hookRegistry) {
        this(client, workspace, parentApprover, auditLogger, eventBus, hookRegistry, null, null);
    }

    public SubAgentRunner(
            LlmClient client,
            Workspace workspace,
            ToolApprover parentApprover,
            AuditLogger auditLogger,
            EventBus eventBus,
            HookRegistry hookRegistry,
            BiConsumer<Usage, Long> usageCallback,
            Supplier<String> parentSessionIdSupplier) {
        this.client = Objects.requireNonNull(client, "client 不能为空");
        this.workspace = Objects.requireNonNull(workspace, "workspace 不能为空");
        this.parentApprover = parentApprover == null ? ToolApprover.DENY_ALL : parentApprover;
        this.auditLogger = auditLogger == null ? AuditLogger.NOOP : auditLogger;
        this.eventBus = eventBus == null ? new EventBus() : eventBus;
        this.hookRegistry = hookRegistry == null ? new HookRegistry() : hookRegistry;
        this.usageCallback = usageCallback;
        if (parentSessionIdSupplier != null) {
            this.parentSessionIdSupplier = parentSessionIdSupplier;
        }
    }

    public void setUsageCallback(BiConsumer<Usage, Long> usageCallback) {
        this.usageCallback = usageCallback;
    }

    public void setParentSessionIdSupplier(Supplier<String> parentSessionIdSupplier) {
        this.parentSessionIdSupplier = parentSessionIdSupplier == null ? () -> "" : parentSessionIdSupplier;
    }

    /** 运行单个隔离的子代理任务。不会向外抛出业务异常，而是封装为 {@link SubAgentResult} 返回。 */
    public RunOutcome run(SubAgentTask task) {
        Objects.requireNonNull(task, "task 不能为空");
        String parentSessionId = safeParentSessionId();
        String childSessionId = buildChildSessionId(parentSessionId, task.id());
        String startedAt = Instant.now().toString();
        long startNanos = System.nanoTime();

        Map<String, Object> startData = new LinkedHashMap<>();
        startData.put("taskId", task.id());
        startData.put("role", task.role());
        startData.put("allowWrite", task.allowWrite());
        startData.put("maxSteps", task.maxSteps());
        startData.put("childSessionId", childSessionId);
        startData.put("task", preview(task.task(), 120));
        eventBus.emit(AgentEvent.of(AgentEvent.SUBAGENT_START, parentSessionId, 0, startData));

        List<AgentTool> childTools = buildChildTools(task.allowWrite());
        ToolApprover childApprover = task.allowWrite() ? parentApprover : ToolApprover.DENY_ALL;
        var childPluginManager = new PluginManager(childTools, eventBus, hookRegistry);
        var childAgent = new Agent(
                client,
                childPluginManager,
                childApprover,
                auditLogger,
                new ContextCompactor(),
                null,
                childSessionId,
                "subagent",
                task.role(),
                roleSystemPrompt(task.role(), task.allowWrite()),
                task.maxSteps());

        boolean success = false;
        String output = "";
        String error = "";
        try {
            List<Message> history = childAgent.send(task.task());
            if (!history.isEmpty() && history.getLast() instanceof AssistantMessage assistant) {
                output = assistant.message();
            }
            success = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = "子代理任务被中断：" + (e.getMessage() == null ? "interrupted" : e.getMessage());
        } catch (Exception e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }

        long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
        String finishedAt = Instant.now().toString();
        SessionUsage childSessionUsage = childAgent.usage();
        Usage totalUsage = new Usage(
                childSessionUsage.inputTokens(),
                childSessionUsage.outputTokens(),
                childSessionUsage.totalTokens());

        // 线程安全地将子代理 Token 消耗汇总回父级会话。
        BiConsumer<Usage, Long> callback = this.usageCallback;
        if (callback != null && (childSessionUsage.requests() > 0 || totalUsage.totalTokens() > 0)) {
            callback.accept(totalUsage, durationMs);
        }

        Map<String, Object> endData = new LinkedHashMap<>();
        endData.put("taskId", task.id());
        endData.put("role", task.role());
        endData.put("childSessionId", childSessionId);
        endData.put("success", success);
        endData.put("durationMs", durationMs);
        endData.put("totalTokens", totalUsage.totalTokens());
        if (!success && !error.isBlank()) {
            endData.put("error", error);
        }
        eventBus.emit(AgentEvent.of(AgentEvent.SUBAGENT_END, parentSessionId, 0, endData));

        SubAgentResult result = new SubAgentResult(
                task.id(), task.role(), success, output, error, totalUsage, durationMs);
        TaskRecord record = new TaskRecord(
                task.id(),
                task.role(),
                task.task(),
                task.allowWrite(),
                success,
                preview(output, 160),
                error,
                totalUsage,
                durationMs,
                startedAt,
                finishedAt);
        return new RunOutcome(result, record);
    }

    private List<AgentTool> buildChildTools(boolean allowWrite) {
        List<AgentTool> rawTools = allowWrite
                ? DefaultTools.create(workspace)
                : DefaultTools.createReadOnly(workspace);
        // 递归深度守卫：防御性过滤任何委派/并行调度工具，禁止子代理再次派生孙代理。
        return rawTools.stream()
                .filter(tool -> !FORBIDDEN_CHILD_TOOLS.contains(tool.name()))
                .toList();
    }

    static String roleSystemPrompt(String role, boolean allowWrite) {
        String roleGuide = switch (role) {
            case SubAgentTask.ROLE_REVIEWER ->
                    "你是一名严谨的代码审查子代理（reviewer）。请仔细阅读相关文件，识别缺陷、边界问题、安全隐患与改进建议，并给出简洁清晰的审查结论。";
            case SubAgentTask.ROLE_IMPLEMENTER ->
                    "你是一名专注代码实现的子代理（implementer）。请先阅读上下文文件再执行改动，严格遵守工作目录沙箱与审批策略，并在最后总结修改结果。";
            case SubAgentTask.ROLE_RESEARCH ->
                    "你是一名专注调研分析的子代理（research）。请高效浏览工作目录与文件内容，提炼关键事实、路径和结论，直接向父代理汇报。";
            default ->
                    "你是一名职责明确的编程子代理（" + role + "）。请专注于完成委派的子任务，并向父代理返回简洁准确的结果。";
        };
        String boundary = allowWrite
                ? "当前允许使用工作目录内的读写与命令工具，但所有写入与 Shell 操作仍须经过父级权限审批与安全 Hook 校验；不允许再次委派子代理。"
                : "当前处于只读隔离模式：仅允许使用只读工具（runtime_version、list_files、read_file），禁止写入文件、执行 Shell 命令或再次委派子代理。";
        return roleGuide + "\n" + boundary;
    }

    private String safeParentSessionId() {
        try {
            String value = parentSessionIdSupplier.get();
            return value == null ? "" : value;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String buildChildSessionId(String parentSessionId, String taskId) {
        String safeParent = sanitizeId(parentSessionId.isBlank() ? "parent" : parentSessionId);
        String safeTask = sanitizeId(taskId);
        return safeParent + "-sub-" + safeTask;
    }

    private static String sanitizeId(String raw) {
        String cleaned = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.isBlank() ? "id" : cleaned;
    }

    private static String preview(String text, int maxLen) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String singleLine = text.replaceAll("\\s+", " ").trim();
        return singleLine.length() <= maxLen ? singleLine : singleLine.substring(0, maxLen - 3) + "...";
    }
}
