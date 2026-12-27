package io.github.x03b5.agent.hooks;

/**
 * 工具执行完成后、结果回填给模型前的检查/脱敏/转换钩子。
 */
@FunctionalInterface
public interface AfterToolHook {
    String afterTool(ToolAfterContext ctx);
}
