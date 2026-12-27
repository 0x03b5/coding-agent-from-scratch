package io.github.x03b5.agent.hooks;

/**
 * 工具审批与执行前的拦截/参数改写钩子。
 */
@FunctionalInterface
public interface BeforeToolHook {
    HookDecision beforeTool(ToolHookContext ctx);
}
