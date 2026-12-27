package io.github.x03b5.agent.plugins;

import java.io.PrintStream;
import java.util.Objects;

/**
 * 可选内置事件追踪插件（{@code console-tracer}，通过 {@code --trace-events} 启用）：
 * 订阅 {@code EventBus} 并将每条生命周期事件以简洁的 {@code [event] ...} 格式输出到标准错误流。
 */
public final class ConsoleTracerPlugin implements AgentPlugin {
    private final PrintStream out;

    public ConsoleTracerPlugin() {
        this(System.err);
    }

    public ConsoleTracerPlugin(PrintStream out) {
        this.out = Objects.requireNonNull(out, "out 不能为空");
    }

    @Override
    public String name() {
        return "console-tracer";
    }

    @Override
    public String description() {
        return "订阅事件总线并将实时生命周期事件输出到 stderr";
    }

    @Override
    public void register(PluginContext ctx) {
        ctx.onEvent(event -> out.println("[event] " + event.format()));
    }
}
