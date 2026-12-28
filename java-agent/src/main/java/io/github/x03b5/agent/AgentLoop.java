package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.hooks.ToolAfterContext;
import io.github.x03b5.agent.hooks.ToolHookContext;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.ToolRisk;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class AgentLoop {
    static final int MAX_STEPS = 12;
    private static final int TOOL_OUTPUT_PREVIEW_LIMIT = 2000;
    private final LlmClient client;
    private final PluginManager pluginManager;
    private final ToolApprover approver;
    private final AuditLogger auditLogger;
    private final int maxSteps;
    private final Set<String> sessionApproved = new HashSet<>();

    public AgentLoop(LlmClient client, List<AgentTool> tools) {
        this(client, tools, ToolApprover.DENY_ALL, AuditLogger.NOOP);
    }

    public AgentLoop(LlmClient client, List<AgentTool> tools, ToolApprover approver) {
        this(client, tools, approver, AuditLogger.NOOP);
    }

    public AgentLoop(LlmClient client, List<AgentTool> tools, ToolApprover approver, AuditLogger auditLogger) {
        this(client, tools, approver, auditLogger, new EventBus(), new HookRegistry());
    }

    public AgentLoop(
            LlmClient client,
            List<AgentTool> tools,
            ToolApprover approver,
            AuditLogger auditLogger,
            EventBus eventBus,
            HookRegistry hookRegistry) {
        this(client, new PluginManager(tools, eventBus, hookRegistry), approver, auditLogger);
    }

    public AgentLoop(
            LlmClient client,
            PluginManager pluginManager,
            ToolApprover approver,
            AuditLogger auditLogger) {
        this(client, pluginManager, approver, auditLogger, MAX_STEPS);
    }

    public AgentLoop(
            LlmClient client,
            PluginManager pluginManager,
            ToolApprover approver,
            AuditLogger auditLogger,
            int maxSteps) {
        this.client = Objects.requireNonNull(client, "client 不能为空");
        this.pluginManager = pluginManager == null ? new PluginManager(List.of()) : pluginManager;
        this.approver = approver == null ? ToolApprover.DENY_ALL : approver;
        this.auditLogger = auditLogger == null ? AuditLogger.NOOP : auditLogger;
        if (maxSteps < 1) {
            throw new IllegalArgumentException("maxSteps 必须大于等于 1");
        }
        this.maxSteps = maxSteps;
    }

    public void run(List<Message> messages) throws IOException, InterruptedException {
        run(messages, null);
    }

    public void run(List<Message> messages, Consumer<String> onText) throws IOException, InterruptedException {
        run(messages, onText, SessionUsage.ZERO);
    }

    SessionUsage run(List<Message> messages, Consumer<String> onText, SessionUsage initialUsage)
            throws IOException, InterruptedException {
        return run(messages, onText, initialUsage, "");
    }

    SessionUsage run(List<Message> messages, Consumer<String> onText, SessionUsage initialUsage, String sessionId)
            throws IOException, InterruptedException {
        return run(messages, onText, initialUsage, sessionId, () -> false);
    }

    SessionUsage run(
            List<Message> messages,
            Consumer<String> onText,
            SessionUsage initialUsage,
            String sessionId,
            BooleanSupplier isCancelled) throws IOException, InterruptedException {
        SessionUsage usage = initialUsage == null ? SessionUsage.ZERO : initialUsage;
        String safeSessionId = sessionId == null ? "" : sessionId;
        BooleanSupplier cancelCheck = isCancelled == null ? () -> false : isCancelled;
        EventBus eventBus = pluginManager.eventBus();
        Consumer<String> effectiveOnText = onText == null ? null : delta -> {
            checkCancelled(cancelCheck);
            onText.accept(delta);
        };

        for (int step = 1; step <= maxSteps; step++) {
            checkCancelled(cancelCheck);
            // 1. 每步动态读取最新工具清单（自动涵盖插件注册的工具），保留模型原始决策。
            List<AgentTool> currentTools = pluginManager.tools();
            var snapshot = List.copyOf(messages);

            Map<String, Object> reqData = new LinkedHashMap<>();
            reqData.put("messageCount", snapshot.size());
            reqData.put("toolCount", currentTools.size());
            reqData.put("stream", effectiveOnText != null);
            eventBus.emit(AgentEvent.of(AgentEvent.LLM_REQUEST, safeSessionId, step, reqData));

            long startNanos = System.nanoTime();
            AssistantMessage reply = effectiveOnText == null ? client.chat(snapshot, currentTools)
                    : client.stream(snapshot, currentTools, effectiveOnText);
            checkCancelled(cancelCheck);
            long measuredMs = (System.nanoTime() - startNanos) / 1_000_000;
            long durationMs = reply.durationMs() > 0 ? reply.durationMs() : measuredMs;
            usage = usage.record(reply.usage(), durationMs);
            messages.add(reply);

            Map<String, Object> respData = new LinkedHashMap<>();
            respData.put("toolCallCount", reply.toolCalls().size());
            respData.put("durationMs", durationMs);
            respData.put("inputTokens", reply.usage().inputTokens());
            respData.put("outputTokens", reply.usage().outputTokens());
            respData.put("totalTokens", reply.usage().totalTokens());
            eventBus.emit(AgentEvent.of(AgentEvent.LLM_RESPONSE, safeSessionId, step, respData));

            // 2. 只有模型不再要求调用工具时，才得到最终回答。
            if (reply.toolCalls().isEmpty()) {
                return usage;
            }
            if (step == maxSteps) {
                throw new MaxStepsExceededException(maxSteps);
            }

            // 3. 按调用顺序经过 BeforeHook → 审批 → 工具执行 → AfterHook 并记录审计与事件。
            List<ToolResult> results = new ArrayList<>();
            for (ToolCall call : reply.toolCalls()) {
                checkCancelled(cancelCheck);
                results.add(execute(call, step, safeSessionId, currentTools, cancelCheck));
            }
            messages.add(new ToolResults(results));
        }
        return usage;
    }

    static void checkCancelled(BooleanSupplier isCancelled) {
        if ((isCancelled != null && isCancelled.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
            throw new TurnCancelledException("当前轮次已取消");
        }
    }

    void clearSessionApprovals() {
        sessionApproved.clear();
    }

    EventBus eventBus() {
        return pluginManager.eventBus();
    }

    HookRegistry hookRegistry() {
        return pluginManager.hookRegistry();
    }

    PluginManager pluginManager() {
        return pluginManager;
    }

    private ToolResult execute(
            ToolCall call, int step, String sessionId, List<AgentTool> currentTools, BooleanSupplier cancelCheck) {
        checkCancelled(cancelCheck);
        EventBus eventBus = pluginManager.eventBus();
        HookRegistry hookRegistry = pluginManager.hookRegistry();

        AgentTool matched = null;
        for (AgentTool tool : currentTools) {
            if (tool.name().equals(call.name())) {
                matched = tool;
                break;
            }
        }

        if (matched == null) {
            String errMsg = "未知工具：" + call.name();
            emitToolBefore(eventBus, sessionId, step, call.name(), call.id(), "UNKNOWN", call.name(), call.input());
            auditLogger.log(new AuditEvent(
                    Instant.now().toString(), call.name(), ToolRisk.READ_ONLY,
                    ApprovalDecision.DENY, 0, true, errMsg));
            emitToolAfter(eventBus, sessionId, step, call.name(), call.id(), "UNKNOWN", true, 0, "UNKNOWN_TOOL", null, errMsg);
            return new ToolResult(call.id(), errMsg, true);
        }

        // 1. 发布 tool_before 生命周期事件
        String initialSummary = matched.approvalSummary(call.input());
        emitToolBefore(eventBus, sessionId, step, matched.name(), call.id(), matched.risk().name(), initialSummary, call.input());

        // 2. 依次运行 beforeTool Hook（支持改写输入或直接拦截）
        HookRegistry.BeforeResult before = hookRegistry.runBeforeTool(
                new ToolHookContext(sessionId, step, matched.name(), matched.risk(), call.input()));
        checkCancelled(cancelCheck);
        if (before.blocked()) {
            String reason = before.reason();
            String summary = matched.approvalSummary(before.effectiveInput());
            String blockedMsg = "Hook 拦截了本次工具调用（" + call.name() + "）：" + reason;
            auditLogger.log(new AuditEvent(
                    Instant.now().toString(), matched.name(), matched.risk(),
                    ApprovalDecision.BLOCKED_BY_HOOK, 0, true, "Hook 拦截：" + reason + " | " + summary));
            emitToolAfter(eventBus, sessionId, step, matched.name(), call.id(),
                    matched.risk().name(), true, 0, "blocked_by_hook", reason, blockedMsg);
            return new ToolResult(call.id(), blockedMsg, true);
        }

        // 3. 权限审批
        JsonNode effectiveInput = before.effectiveInput();
        String summary = matched.approvalSummary(effectiveInput);
        ApprovalDecision decision;
        if (matched.risk() == ToolRisk.READ_ONLY) {
            decision = ApprovalDecision.ALLOW_ONCE;
        } else if (sessionApproved.contains(matched.name())) {
            decision = ApprovalDecision.ALLOW_SESSION;
        } else {
            checkCancelled(cancelCheck);
            var request = new ApprovalRequest(matched.name(), matched.risk(), summary, effectiveInput, call.id());
            ApprovalDecision answer = approver.approve(request);
            checkCancelled(cancelCheck);
            decision = answer == null ? ApprovalDecision.DENY : answer;
            if (decision == ApprovalDecision.DENY) {
                String deniedMsg = "用户拒绝了本次工具调用（" + call.name() + "）";
                auditLogger.log(new AuditEvent(
                        Instant.now().toString(), matched.name(), matched.risk(),
                        ApprovalDecision.DENY, 0, true, summary));
                emitToolAfter(eventBus, sessionId, step, matched.name(), call.id(),
                        matched.risk().name(), true, 0, ApprovalDecision.DENY.name(), null, deniedMsg);
                return new ToolResult(call.id(), deniedMsg, true);
            }
            if (decision == ApprovalDecision.ALLOW_SESSION) {
                sessionApproved.add(matched.name());
            }
        }

        // 4. 执行工具并记录审计日志
        checkCancelled(cancelCheck);
        long startNanos = System.nanoTime();
        String rawOutput;
        boolean isError;
        String errorMessage = null;
        try {
            rawOutput = matched.execute(effectiveInput);
            isError = false;
        } catch (IllegalArgumentException | IOException e) {
            rawOutput = "工具执行失败：" + e.getMessage();
            isError = true;
            errorMessage = e.getMessage();
        }
        checkCancelled(cancelCheck);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
        auditLogger.log(new AuditEvent(
                Instant.now().toString(),
                matched.name(),
                matched.risk(),
                decision,
                elapsedMs,
                isError,
                isError ? summary + " [失败: " + errorMessage + "]" : summary));

        // 5. 依次运行 afterTool Hook（检查、脱敏或转换输出）
        String finalOutput = hookRegistry.runAfterTool(new ToolAfterContext(
                sessionId, step, matched.name(), matched.risk(), effectiveInput, rawOutput, isError, elapsedMs));

        // 6. 发布 tool_after 生命周期事件
        emitToolAfter(eventBus, sessionId, step, matched.name(), call.id(),
                matched.risk().name(), isError, elapsedMs, decision.name(), null, finalOutput);

        return new ToolResult(call.id(), finalOutput, isError);
    }

    private static void emitToolBefore(
            EventBus eventBus,
            String sessionId,
            int step,
            String toolName,
            String toolUseId,
            String risk,
            String summary,
            JsonNode input) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", toolName);
        data.put("toolUseId", toolUseId);
        data.put("risk", risk);
        if (summary != null && !summary.isBlank()) {
            data.put("summary", summary);
        }
        data.put("input", input == null ? JsonNodeFactory.instance.objectNode() : input.deepCopy());
        eventBus.emit(AgentEvent.of(AgentEvent.TOOL_BEFORE, sessionId, step, data));
    }

    private static void emitToolAfter(
            EventBus eventBus,
            String sessionId,
            int step,
            String toolName,
            String toolUseId,
            String risk,
            boolean error,
            long durationMs,
            String decision,
            String reason,
            String output) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", toolName);
        data.put("toolUseId", toolUseId);
        data.put("risk", risk);
        data.put("error", error);
        data.put("durationMs", durationMs);
        data.put("decision", decision);
        if (reason != null && !reason.isBlank()) {
            data.put("reason", reason);
        }
        if (output != null) {
            data.put("outputPreview", truncatePreview(output, TOOL_OUTPUT_PREVIEW_LIMIT));
        }
        eventBus.emit(AgentEvent.of(AgentEvent.TOOL_AFTER, sessionId, step, data));
    }

    private static String truncatePreview(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, limit) + "... [truncated]";
    }
}
