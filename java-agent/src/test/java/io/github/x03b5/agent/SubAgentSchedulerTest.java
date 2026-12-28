package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.plugins.SafetyGuardPlugin;
import io.github.x03b5.agent.plugins.SecretRedactorPlugin;
import io.github.x03b5.agent.subagent.SubAgentPlugin;
import io.github.x03b5.agent.subagent.SubAgentResult;
import io.github.x03b5.agent.subagent.SubAgentRunner;
import io.github.x03b5.agent.subagent.SubAgentTask;
import io.github.x03b5.agent.subagent.TaskScheduler;
import io.github.x03b5.agent.tools.DefaultTools;
import io.github.x03b5.agent.tools.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 Stage 6 SubAgent 委派与虚拟线程有界并发调度器核心能力：
 * <ul>
 *   <li>{@code delegate_task} 上下文隔离、只读默认阻止 {@code write_file}、{@code allow_write=true} 继承父审批与 Hook；</li>
 *   <li>递归深度守卫（子代理永不获得 {@code delegate_task}/{@code run_parallel_tasks}）；</li>
 *   <li>Token 汇总回父级 {@link SessionUsage}、{@code subagent_start}/{@code subagent_end} 生命周期事件；</li>
 *   <li>{@link TaskScheduler} / {@code run_parallel_tasks} 并发峰值验证、结果保序、故障隔离与 {@code /tasks} 历史；</li>
 *   <li>Stage 6 CLI 参数解析（{@code --mcp-config}、{@code --max-concurrency}、{@code --help}）。</li>
 * </ul>
 */
class SubAgentSchedulerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void delegateTaskEnforcesReadOnlyRecursionGuardUsageRollupAndEvents(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("doc.txt"), "API_KEY=sk-demo-subagent123456\nhello subagent\n",
                StandardCharsets.UTF_8);

        var eventBus = new EventBus(100);
        var hookRegistry = new HookRegistry();
        var workspace = new Workspace(tempDir);
        var pluginManager = new PluginManager(DefaultTools.create(workspace), eventBus, hookRegistry);
        pluginManager.register(new SafetyGuardPlugin());
        pluginManager.register(new SecretRedactorPlugin());

        var childObservedTools = new CopyOnWriteArrayList<String>();
        var childObservedSystemPrompt = new CopyOnWriteArrayList<String>();

        LlmClient mockLlm = (messages, tools) -> {
            boolean isParent = tools.stream().anyMatch(t -> "delegate_task".equals(t.name()));
            if (isParent) {
                if (messages.size() == 2) {
                    ObjectNode args = JSON.createObjectNode()
                            .put("role", "research")
                            .put("task", "读取 doc.txt 并尝试写入 hack.txt");
                    return new AssistantMessage("委派研究子代理", List.of(
                            new ToolCall("p1", "delegate_task", args)),
                            null, Usage.of(100, 20), 10);
                }
                ToolResult result = ((ToolResults) messages.get(3)).results().getFirst();
                assertFalse(result.error());
                JsonNode parsed = JSON.readTree(result.content());
                assertTrue(parsed.get("success").asBoolean());
                assertEquals("research", parsed.get("role").asText());
                assertEquals(110, parsed.at("/usage/total_tokens").asLong());
                assertTrue(parsed.get("output").asText().contains("[REDACTED]"));
                assertTrue(parsed.get("output").asText().contains("未知工具：write_file"));
                return new AssistantMessage("父代理整合完成", List.of(), null, Usage.of(120, 30), 12);
            } else {
                // 子代理视角：验证隔离历史（没有父级消息）+ 递归守卫 + 只读工具集合
                if (childObservedTools.isEmpty()) {
                    tools.forEach(t -> childObservedTools.add(t.name()));
                    if (messages.getFirst() instanceof SystemMessage(String text)) {
                        childObservedSystemPrompt.add(text);
                    }
                }
                if (messages.size() == 2) {
                    return new AssistantMessage("尝试读取与写入", List.of(
                            new ToolCall("c1", "read_file", JSON.createObjectNode().put("path", "doc.txt")),
                            new ToolCall("c2", "write_file", JSON.createObjectNode().put("path", "hack.txt").put("content", "bad"))),
                            null, Usage.of(40, 15), 8);
                }
                var results = ((ToolResults) messages.get(3)).results();
                String readOut = results.get(0).content();
                String writeOut = results.get(1).content();
                assertTrue(results.get(1).error());
                return new AssistantMessage("read=" + readOut + " | write=" + writeOut,
                        List.of(), null, Usage.of(45, 10), 7);
            }
        };

        var runner = new SubAgentRunner(mockLlm, workspace, ToolApprover.DENY_ALL, AuditLogger.NOOP, eventBus, hookRegistry);
        var scheduler = new TaskScheduler(runner, 2);
        pluginManager.register(new SubAgentPlugin(scheduler));

        var parentAgent = new Agent(mockLlm, pluginManager, ToolApprover.DENY_ALL, AuditLogger.NOOP,
                new ContextCompactor(), null, "parent-sess", "demo", "mock");
        runner.setUsageCallback(parentAgent::recordExternalUsage);
        runner.setParentSessionIdSupplier(parentAgent::sessionId);

        List<Message> history = parentAgent.send("委派子任务");
        assertEquals("父代理整合完成", ((AssistantMessage) history.getLast()).message());

        // 1. 只读子代理绝不暴露写入/Shell工具，也绝不暴露递归委派工具
        assertEquals(List.of("runtime_version", "list_files", "read_file"), childObservedTools);
        assertFalse(Files.exists(tempDir.resolve("hack.txt")));
        assertTrue(childObservedSystemPrompt.getFirst().contains("research"));

        // 2. Token 汇总：父(120 + 150 = 270) + 子(55 + 55 = 110) = 380
        assertEquals(380, parentAgent.usage().totalTokens());
        assertEquals(100 + 120 + 40 + 45, parentAgent.usage().inputTokens());
        assertEquals(20 + 30 + 15 + 10, parentAgent.usage().outputTokens());

        // 3. EventBus 发布 subagent_start 与 subagent_end（携带父 sessionId）
        List<AgentEvent> subEvents = eventBus.recentEvents(100).stream()
                .filter(e -> AgentEvent.SUBAGENT_START.equals(e.type()) || AgentEvent.SUBAGENT_END.equals(e.type()))
                .toList();
        assertEquals(2, subEvents.size());
        assertEquals(AgentEvent.SUBAGENT_START, subEvents.get(0).type());
        assertEquals("parent-sess", subEvents.get(0).sessionId());
        assertEquals(AgentEvent.SUBAGENT_END, subEvents.get(1).type());
        assertEquals(true, subEvents.get(1).data().get("success"));
        assertEquals(110L, subEvents.get(1).data().get("totalTokens"));

        // 4. 任务历史已记录
        assertEquals(1, scheduler.recentTasks(10).size());
        assertTrue(scheduler.formatHistory(10).contains("role=research(ro)"));
    }

    @Test
    void allowWriteChildStillEnforcesParentApproverSafetyGuardAndRecursionGuard(@TempDir Path tempDir)
            throws Exception {
        var workspace = new Workspace(tempDir);
        var eventBus = new EventBus();
        var hookRegistry = new HookRegistry();
        var parentPlugins = new PluginManager(DefaultTools.create(workspace), eventBus, hookRegistry);
        parentPlugins.register(new SafetyGuardPlugin());

        var observedWriteChildTools = new CopyOnWriteArrayList<String>();
        AtomicInteger approverCalls = new AtomicInteger();
        ToolApprover parentApprover = req -> {
            approverCalls.incrementAndGet();
            return "write_file".equals(req.toolName()) ? ApprovalDecision.ALLOW_ONCE : ApprovalDecision.DENY;
        };

        LlmClient childLlm = (messages, tools) -> {
            if (observedWriteChildTools.isEmpty()) {
                tools.forEach(t -> observedWriteChildTools.add(t.name()));
            }
            if (messages.size() == 2) {
                return new AssistantMessage("尝试写入安全文件与敏感 .env", List.of(
                        new ToolCall("w1", "write_file", JSON.createObjectNode().put("path", "created.txt").put("content", "ok")),
                        new ToolCall("w2", "write_file", JSON.createObjectNode().put("path", ".env").put("content", "SECRET=1"))),
                        null, Usage.of(30, 10), 5);
            }
            var results = ((ToolResults) messages.get(3)).results();
            assertFalse(results.get(0).error());
            assertTrue(results.get(1).error());
            assertTrue(results.get(1).content().contains("Hook 拦截"));
            return new AssistantMessage("写入完成且 .env 被拦截", List.of(), null, Usage.of(35, 12), 5);
        };

        var runner = new SubAgentRunner(childLlm, workspace, parentApprover, AuditLogger.NOOP, eventBus, hookRegistry);
        var outcome = runner.run(new SubAgentTask("impl-1", "implementer", "创建文件", true, 4));

        assertTrue(outcome.result().success());
        assertEquals("ok", Files.readString(tempDir.resolve("created.txt")));
        assertFalse(Files.exists(tempDir.resolve(".env")));
        // safety-guard 拦截 .env 后不进审批，只有 created.txt 走 1 次审批
        assertEquals(1, approverCalls.get());
        // 即使 allowWrite=true，也绝不暴露递归委派工具
        assertTrue(observedWriteChildTools.contains("write_file"));
        assertFalse(observedWriteChildTools.contains("delegate_task"));
        assertFalse(observedWriteChildTools.contains("run_parallel_tasks"));
    }

    @Test
    void parallelTaskSchedulerBoundsConcurrencyPreservesOrderIsolatesFailuresAndRecordsHistory(@TempDir Path tempDir)
            throws Exception {
        var workspace = new Workspace(tempDir);
        var eventBus = new EventBus(100);
        var hookRegistry = new HookRegistry();

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxObserved = new AtomicInteger();

        LlmClient concurrentLlm = (messages, tools) -> {
            String prompt = ((UserMessage) messages.get(1)).message();
            int current = inFlight.incrementAndGet();
            maxObserved.accumulateAndGet(current, Math::max);
            try {
                // 让靠前的任务故意更慢，验证返回顺序依然严格按输入顺序排列
                if (prompt.contains("FAIL_ME")) {
                    Thread.sleep(60);
                    throw new IOException("模拟单个子代理模型故障");
                }
                long delayMs = prompt.contains("SLOW_FIRST") ? 180 : 80;
                Thread.sleep(delayMs);
                return new AssistantMessage("done:" + prompt, List.of(), null, Usage.of(20, 10), delayMs);
            } finally {
                inFlight.decrementAndGet();
            }
        };

        var runner = new SubAgentRunner(concurrentLlm, workspace, ToolApprover.DENY_ALL, AuditLogger.NOOP, eventBus, hookRegistry);
        var scheduler = new TaskScheduler(runner, 2);

        var pluginManager = new PluginManager(DefaultTools.create(workspace), eventBus, hookRegistry);
        pluginManager.register(new SubAgentPlugin(scheduler));

        // 通过父 Agent 调用 run_parallel_tasks 工具验证端到端集成 + Token 汇总
        LlmClient parentLlm = (messages, tools) -> {
            if (messages.size() == 2) {
                ArrayNode tasks = JSON.createArrayNode();
                List<String> specs = List.of("SLOW_FIRST", "t2", "FAIL_ME", "t4", "t5", "t6");
                for (int i = 0; i < specs.size(); i++) {
                    ObjectNode item = JSON.createObjectNode();
                    item.put("id", "task-" + (i + 1));
                    item.put("role", i % 2 == 0 ? "research" : "reviewer");
                    item.put("task", specs.get(i));
                    tasks.add(item);
                }
                ObjectNode input = JSON.createObjectNode();
                input.set("tasks", tasks);
                input.put("max_concurrency", 2);
                return new AssistantMessage("并发调度 6 项任务", List.of(
                        new ToolCall("par-1", "run_parallel_tasks", input)),
                        null, Usage.of(50, 20), 5);
            }
            ToolResult toolResult = ((ToolResults) messages.get(3)).results().getFirst();
            assertFalse(toolResult.error());
            JsonNode payload = JSON.readTree(toolResult.content());
            assertEquals(6, payload.get("total").asInt());
            assertEquals(5, payload.get("succeeded").asInt());
            assertEquals(1, payload.get("failed").asInt());
            assertEquals(2, payload.get("max_concurrency").asInt());

            List<String> ids = new ArrayList<>();
            for (JsonNode r : payload.get("results")) {
                ids.add(r.get("id").asText());
            }
            assertEquals(List.of("task-1", "task-2", "task-3", "task-4", "task-5", "task-6"), ids);
            assertTrue(payload.at("/results/0/success").asBoolean());
            assertEquals("done:SLOW_FIRST", payload.at("/results/0/output").asText());
            assertFalse(payload.at("/results/2/success").asBoolean());
            assertTrue(payload.at("/results/2/error").asText().contains("模拟单个子代理模型故障"));
            assertTrue(payload.at("/results/5/success").asBoolean());

            return new AssistantMessage("并发批次汇总完毕", List.of(), null, Usage.of(60, 15), 5);
        };

        var parentAgent = new Agent(parentLlm, pluginManager, ToolApprover.DENY_ALL, AuditLogger.NOOP,
                new ContextCompactor(), null, "par-sess", "demo", "mock");
        runner.setUsageCallback(parentAgent::recordExternalUsage);
        runner.setParentSessionIdSupplier(parentAgent::sessionId);

        List<Message> history = parentAgent.send("执行 6 项并发子任务");
        assertEquals("并发批次汇总完毕", ((AssistantMessage) history.getLast()).message());

        // 严格验证并发峰值达到 2 且不超过 2
        assertEquals(2, maxObserved.get(), "6 个任务以 maxConcurrency=2 调度时峰值并发必须严格受控为 2");

        // 5 个成功子任务各消耗 30 tokens = 150；父代理消耗 70 + 75 = 145；合计 295
        assertEquals(295, parentAgent.usage().totalTokens());

        // /tasks 历史记录全部 6 项（含失败项）
        assertEquals(6, scheduler.recentTasks(10).size());
        String formatted = scheduler.formatHistory(10);
        assertTrue(formatted.contains("[FAILED]"));
        assertTrue(formatted.contains("[OK]"));

        // EventBus 记录 6 对 subagent_start / subagent_end
        long starts = eventBus.recentEvents(100).stream().filter(e -> AgentEvent.SUBAGENT_START.equals(e.type())).count();
        long ends = eventBus.recentEvents(100).stream().filter(e -> AgentEvent.SUBAGENT_END.equals(e.type())).count();
        assertEquals(6, starts);
        assertEquals(6, ends);
    }

    @Test
    void schedulerRejectsEmptyOrOversizedBatches(@TempDir Path tempDir) throws Exception {
        var runner = new SubAgentRunner((m, t) -> new AssistantMessage("ok"),
                new Workspace(tempDir), ToolApprover.DENY_ALL, AuditLogger.NOOP, new EventBus(), new HookRegistry());
        var scheduler = new TaskScheduler(runner, 3);

        assertThrows(IllegalArgumentException.class, () -> scheduler.runParallel(List.of(), null));

        List<SubAgentTask> tooMany = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            tooMany.add(new SubAgentTask("t" + i, "research", "task " + i));
        }
        assertThrows(IllegalArgumentException.class, () -> scheduler.runParallel(tooMany, null));

        // 单任务正常执行
        List<SubAgentResult> single = scheduler.runParallel(List.of(new SubAgentTask("ok-1", "research", "hi")), 5);
        assertEquals(1, single.size());
        assertTrue(single.getFirst().success());
    }

    @Test
    void parsesStage6CliFlagsAndRejectsInvalidValues() {
        AgentContext.CliOptions separate = AgentContext.parseArgs(new String[]{
                "--local", "chat",
                "--mcp-config", "/tmp/my-mcp.json",
                "--max-concurrency", "4"
        });
        assertFalse(separate.help());
        assertEquals(Path.of("/tmp/my-mcp.json"), separate.mcpConfigPath());
        assertEquals(4, separate.maxConcurrency());

        AgentContext.CliOptions inline = AgentContext.parseArgs(new String[]{
                "--mcp-config=/tmp/inline-mcp.json",
                "--max-concurrency=2",
                "--help"
        });
        assertTrue(inline.help());
        assertEquals(Path.of("/tmp/inline-mcp.json"), inline.mcpConfigPath());
        assertEquals(2, inline.maxConcurrency());

        assertTrue(AgentContext.parseArgs(new String[]{"-h"}).help());
        assertEquals(TaskScheduler.DEFAULT_MAX_CONCURRENCY, AgentContext.parseArgs(new String[]{"--local"}).maxConcurrency());

        assertThrows(IllegalArgumentException.class, () -> AgentContext.parseArgs(new String[]{"--mcp-config"}));
        assertThrows(IllegalArgumentException.class, () -> AgentContext.parseArgs(new String[]{"--mcp-config="}));
        assertThrows(IllegalArgumentException.class, () -> AgentContext.parseArgs(new String[]{"--max-concurrency", "0"}));
        assertThrows(IllegalArgumentException.class, () -> AgentContext.parseArgs(new String[]{"--max-concurrency=6"}));
        assertThrows(IllegalArgumentException.class, () -> AgentContext.parseArgs(new String[]{"--max-concurrency", "abc"}));
    }
}
