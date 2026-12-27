package io.github.x03b5.agent.plugins;

import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.AfterToolHook;
import io.github.x03b5.agent.hooks.BeforeToolHook;
import io.github.x03b5.agent.tools.AgentTool;
import java.util.function.Consumer;

/**
 * 暴露给 {@link AgentPlugin#register(PluginContext)} 的注册上下文。
 */
public interface PluginContext {
    void registerTool(AgentTool tool);

    EventBus.Subscription onEvent(Consumer<AgentEvent> listener);

    void addBeforeToolHook(BeforeToolHook hook);

    void addAfterToolHook(AfterToolHook hook);
}
