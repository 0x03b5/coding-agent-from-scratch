package io.github.x03b5.agent.plugins;

import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.AfterToolHook;
import io.github.x03b5.agent.hooks.BeforeToolHook;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.tools.AgentTool;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 统一管理已注册插件及其贡献的工具、Hook 与事件监听器。
 */
public final class PluginManager {

    public record PluginInfo(
            String name,
            String description,
            List<String> addedTools,
            int beforeHooks,
            int afterHooks,
            int eventListeners) {
        public PluginInfo {
            addedTools = List.copyOf(addedTools);
        }
    }

    private final CopyOnWriteArrayList<AgentTool> tools = new CopyOnWriteArrayList<>();
    private final EventBus eventBus;
    private final HookRegistry hookRegistry;
    private final CopyOnWriteArrayList<PluginInfo> registeredPlugins = new CopyOnWriteArrayList<>();

    public PluginManager(List<AgentTool> baseTools) {
        this(baseTools, new EventBus(), new HookRegistry());
    }

    public PluginManager(List<AgentTool> baseTools, EventBus eventBus, HookRegistry hookRegistry) {
        this.eventBus = eventBus == null ? new EventBus() : eventBus;
        this.hookRegistry = hookRegistry == null ? new HookRegistry() : hookRegistry;
        if (baseTools != null) {
            for (AgentTool tool : baseTools) {
                registerTool(tool);
            }
        }
    }

    public synchronized void registerTool(AgentTool tool) {
        Objects.requireNonNull(tool, "tool 不能为空");
        String name = tool.name();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("工具名称不能为空");
        }
        boolean duplicate = tools.stream().anyMatch(existing -> existing.name().equals(name));
        if (duplicate) {
            throw new IllegalArgumentException("工具名称重复：" + name);
        }
        tools.add(tool);
    }

    public synchronized void register(AgentPlugin plugin) {
        Objects.requireNonNull(plugin, "plugin 不能为空");
        String name = plugin.name();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("插件名称不能为空");
        }
        boolean duplicate = registeredPlugins.stream().anyMatch(info -> info.name().equals(name));
        if (duplicate) {
            throw new IllegalArgumentException("插件已注册：" + name);
        }

        List<String> addedTools = new ArrayList<>();
        int[] counts = new int[3]; // 0=beforeHooks, 1=afterHooks, 2=eventListeners

        PluginContext ctx = new PluginContext() {
            @Override
            public void registerTool(AgentTool tool) {
                PluginManager.this.registerTool(tool);
                addedTools.add(tool.name());
            }

            @Override
            public EventBus.Subscription onEvent(Consumer<AgentEvent> listener) {
                counts[2]++;
                return eventBus.subscribe(listener);
            }

            @Override
            public void addBeforeToolHook(BeforeToolHook hook) {
                hookRegistry.addBeforeToolHook(hook);
                counts[0]++;
            }

            @Override
            public void addAfterToolHook(AfterToolHook hook) {
                hookRegistry.addAfterToolHook(hook);
                counts[1]++;
            }
        };

        plugin.register(ctx);
        String desc = plugin.description() == null ? "" : plugin.description();
        registeredPlugins.add(new PluginInfo(name, desc, addedTools, counts[0], counts[1], counts[2]));
    }

    public List<AgentTool> tools() {
        return List.copyOf(tools);
    }

    public EventBus eventBus() {
        return eventBus;
    }

    public HookRegistry hookRegistry() {
        return hookRegistry;
    }

    public List<PluginInfo> plugins() {
        return List.copyOf(registeredPlugins);
    }

    public String formatSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("已加载插件（").append(registeredPlugins.size()).append("）：");
        if (registeredPlugins.isEmpty()) {
            sb.append(" 无\n");
        } else {
            sb.append('\n');
            for (PluginInfo info : registeredPlugins) {
                sb.append("  - ").append(info.name());
                if (!info.description().isBlank()) {
                    sb.append("：").append(info.description());
                }
                sb.append(" [tools=").append(info.addedTools().size())
                        .append(", beforeHooks=").append(info.beforeHooks())
                        .append(", afterHooks=").append(info.afterHooks())
                        .append(", listeners=").append(info.eventListeners())
                        .append("]\n");
            }
        }
        String toolList = tools.stream()
                .map(t -> t.name() + "(" + t.risk() + ")")
                .collect(Collectors.joining(", "));
        sb.append("已注册工具（").append(tools.size()).append("）：").append(toolList.isEmpty() ? "无" : toolList).append('\n');
        sb.append("Hook 统计：before_tool=").append(hookRegistry.beforeToolHookCount())
                .append(", after_tool=").append(hookRegistry.afterToolHookCount())
                .append(" | 事件监听器：").append(eventBus.listenerCount());
        return sb.toString();
    }
}
