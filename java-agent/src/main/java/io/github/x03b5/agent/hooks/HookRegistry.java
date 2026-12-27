package io.github.x03b5.agent.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 统一管理并按顺序执行工具调用前后的 Hook 管道。
 */
public final class HookRegistry {

    public record BeforeResult(boolean blocked, String reason, JsonNode effectiveInput) {
    }

    private final CopyOnWriteArrayList<BeforeToolHook> beforeHooks = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<AfterToolHook> afterHooks = new CopyOnWriteArrayList<>();

    public void addBeforeToolHook(BeforeToolHook hook) {
        beforeHooks.add(Objects.requireNonNull(hook, "beforeHook 不能为空"));
    }

    public void addAfterToolHook(AfterToolHook hook) {
        afterHooks.add(Objects.requireNonNull(hook, "afterHook 不能为空"));
    }

    public int beforeToolHookCount() {
        return beforeHooks.size();
    }

    public int afterToolHookCount() {
        return afterHooks.size();
    }

    public List<BeforeToolHook> beforeToolHooks() {
        return List.copyOf(beforeHooks);
    }

    public List<AfterToolHook> afterToolHooks() {
        return List.copyOf(afterHooks);
    }

    public BeforeResult runBeforeTool(ToolHookContext initialContext) {
        Objects.requireNonNull(initialContext, "initialContext 不能为空");
        JsonNode currentInput = initialContext.input();
        for (BeforeToolHook hook : beforeHooks) {
            ToolHookContext ctx = new ToolHookContext(
                    initialContext.sessionId(),
                    initialContext.step(),
                    initialContext.toolName(),
                    initialContext.risk(),
                    currentInput);
            HookDecision decision;
            try {
                decision = hook.beforeTool(ctx);
            } catch (RuntimeException ignored) {
                // 故障 Hook 采用 fail-open 策略，避免拖垮 AgentLoop。
                continue;
            }
            if (decision == null) {
                continue;
            }
            switch (decision) {
                case HookDecision.Block(String reason) -> {
                    return new BeforeResult(true, reason, currentInput);
                }
                case HookDecision.Allow(JsonNode modifiedInput) -> {
                    if (modifiedInput != null) {
                        currentInput = modifiedInput;
                    }
                }
            }
        }
        return new BeforeResult(false, null, currentInput);
    }

    public String runAfterTool(ToolAfterContext initialContext) {
        Objects.requireNonNull(initialContext, "initialContext 不能为空");
        String currentOutput = initialContext.output();
        for (AfterToolHook hook : afterHooks) {
            ToolAfterContext ctx = new ToolAfterContext(
                    initialContext.sessionId(),
                    initialContext.step(),
                    initialContext.toolName(),
                    initialContext.risk(),
                    initialContext.input(),
                    currentOutput,
                    initialContext.error(),
                    initialContext.durationMs());
            try {
                String updated = hook.afterTool(ctx);
                if (updated != null) {
                    currentOutput = updated;
                }
            } catch (RuntimeException ignored) {
                // 故障 Hook 采用 fail-open 策略，保留当前输出。
            }
        }
        return currentOutput;
    }
}
