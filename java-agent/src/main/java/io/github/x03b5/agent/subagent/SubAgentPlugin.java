package io.github.x03b5.agent.subagent;

import io.github.x03b5.agent.plugins.AgentPlugin;
import io.github.x03b5.agent.plugins.PluginContext;
import java.util.Objects;

/**
 * 内置 Stage 6 子代理编排插件（{@code subagent-orchestrator}），
 * 统一向主 Agent 注册 {@code delegate_task} 与 {@code run_parallel_tasks} 工具。
 */
public final class SubAgentPlugin implements AgentPlugin {
    public static final String PLUGIN_NAME = "subagent-orchestrator";

    private final TaskScheduler scheduler;

    public SubAgentPlugin(TaskScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler 不能为空");
    }

    @Override
    public String name() {
        return PLUGIN_NAME;
    }

    @Override
    public String description() {
        return "提供 delegate_task 与 run_parallel_tasks 子代理委派与有界并发调度工具";
    }

    @Override
    public void register(PluginContext ctx) {
        ctx.registerTool(new DelegateTaskTool(scheduler));
        ctx.registerTool(new RunParallelTasksTool(scheduler));
    }
}
