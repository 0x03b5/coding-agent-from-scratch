package io.github.x03b5.agent.plugins;

/**
 * 可插拔 Agent 扩展接口，用于在启动或运行时注册自定义工具、生命周期事件监听器与工具 Hook。
 */
public interface AgentPlugin {
    /** 插件唯一标识（如 {@code safety-guard}）。 */
    String name();

    /** 插件用途简述（供 {@code /plugins} 展示）。 */
    String description();

    /** 向 {@link PluginContext} 注册工具、事件监听或 Hook。 */
    void register(PluginContext ctx);
}
