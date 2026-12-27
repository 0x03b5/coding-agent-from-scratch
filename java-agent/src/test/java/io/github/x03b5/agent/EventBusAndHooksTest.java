package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookDecision;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.hooks.ShellHookLoader;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.tools.DefaultTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 Stage 5 核心能力：EventBus（有序分发、环形缓冲区、退订、故障隔离）、
 * Before/After Hook 管道、外部 Shell Hook（.agent/hooks.json）以及 Stage 5 CLI 参数解析。
 */
class EventBusAndHooksTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void eventBusPreservesOrderSupportsRingBufferUnsubscribeAndIsolatesErrors() {
        var bus = new EventBus(3);
        var order = new ArrayList<String>();

        EventBus.Subscription sub1 = bus.subscribe(e -> order.add("s1:" + e.type()));
        bus.subscribe(e -> {
            order.add("boom:" + e.type());
            throw new IllegalStateException("监听器内部崩溃");
        });
        bus.subscribe(e -> order.add("s3:" + e.type()));

        assertEquals(3, bus.listenerCount());

        bus.emit(AgentEvent.of(AgentEvent.TURN_START, "sess-1", 0, Map.of("k", "v")));
        assertEquals(List.of("s1:turn_start", "boom:turn_start", "s3:turn_start"), order);

        // 退订 s1（idempotent close）
        sub1.close();
        sub1.close();
        assertEquals(2, bus.listenerCount());

        bus.emit(AgentEvent.of(AgentEvent.LLM_REQUEST, "sess-1", 1));
        bus.emit(AgentEvent.of(AgentEvent.LLM_RESPONSE, "sess-1", 1));
        bus.emit(AgentEvent.of(AgentEvent.TURN_END, "sess-1", 0));

        assertFalse(order.contains("s1:llm_request"));
        assertTrue(order.contains("s3:turn_end"));

        // 环形缓冲区容量为 3，仅保留最近 3 条
        List<String> recentAll = bus.recentEvents(10).stream().map(AgentEvent::type).toList();
        assertEquals(List.of("llm_request", "llm_response", "turn_end"), recentAll);

        List<String> recent2 = bus.recentEvents(2).stream().map(AgentEvent::type).toList();
        assertEquals(List.of("llm_response", "turn_end"), recent2);
        assertTrue(bus.recentEvents(0).isEmpty());
    }

    @Test
    void agentEmitsCompleteLifecycleEventsAndSurvivesBuggySubscriber(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("hello.txt"), "world", StandardCharsets.UTF_8);

        var bus = new EventBus();
        var seenTypes = new ArrayList<String>();
        bus.subscribe(e -> {
            throw new RuntimeException("故意抛异常的订阅者");
        });
        bus.subscribe(e -> seenTypes.add(e.type()));

        var pluginManager = new PluginManager(DefaultTools.create(tempDir), bus, new HookRegistry());
        var compactor = new ContextCompactor(4096, ContextCompactor.DEFAULT_THRESHOLD_RATIO, 1);

        LlmClient client = (messages, tools) -> {
            if (tools.isEmpty()) {
                return new AssistantMessage("压缩摘要", List.of(), null, Usage.of(20, 10), 5);
            }
            if (messages.size() == 2) {
                return new AssistantMessage("读取文件", List.of(
                        new ToolCall("c1", "read_file", JSON.createObjectNode().put("path", "hello.txt"))),
                        null, Usage.of(30, 10), 8);
            }
            return new AssistantMessage("完成", List.of(), null, Usage.of(40, 12), 9);
        };

        var agent = new Agent(client, pluginManager, ToolApprover.ALLOW_ALL, AuditLogger.NOOP,
                compactor, null, "evt-sess", "demo", "mock");
        agent.send("读 hello.txt");
        agent.send("第二轮");
        CompactionResult compacted = agent.compact();
        assertTrue(compacted.compacted());

        assertEquals(List.of(
                "turn_start", "llm_request", "llm_response", "tool_before", "tool_after",
                "llm_request", "llm_response", "turn_end",
                "turn_start", "llm_request", "llm_response", "turn_end",
                "compaction"
        ), seenTypes);
        assertEquals("evt-sess", bus.recentEvents(1).getFirst().sessionId());
    }

    @Test
    void beforeHookCanModifyInputAndBlockBeforeApproverWithAuditRecord(@TempDir Path tempDir) throws Exception {
        Path auditFile = tempDir.resolve("audit.jsonl");
        var auditLogger = new JsonlAuditLogger(auditFile);
        var bus = new EventBus();
        var hooks = new HookRegistry();

        // Hook 1：将 write_file 的 content 自动追加后缀
        hooks.addBeforeToolHook(ctx -> {
            if ("write_file".equals(ctx.toolName())) {
                ObjectNode modified = ctx.input().deepCopy();
                modified.put("content", modified.path("content").asText("") + " [hooked]");
                return HookDecision.allowWithInput(modified);
            }
            return HookDecision.allow();
        });
        // Hook 2：拦截包含 forbidden 的 shell 命令
        hooks.addBeforeToolHook(ctx -> {
            if ("shell".equals(ctx.toolName()) && ctx.input().path("command").asText("").contains("forbidden")) {
                return HookDecision.block("策略禁止执行 forbidden 命令");
            }
            return HookDecision.allow();
        });
        // AfterHook：为所有成功输出追加标记
        hooks.addAfterToolHook(ctx -> ctx.output() + " [after]");

        AtomicInteger approverCalls = new AtomicInteger();
        ToolApprover spyApprover = req -> {
            approverCalls.incrementAndGet();
            return ApprovalDecision.ALLOW_ONCE;
        };

        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("", List.of(
                    new ToolCall("t1", "shell", JSON.createObjectNode().put("command", "echo forbidden")),
                    new ToolCall("t2", "write_file", JSON.createObjectNode().put("path", "out.txt").put("content", "base"))));
            case 4 -> {
                var results = ((ToolResults) messages.get(3)).results();
                assertTrue(results.get(0).error());
                assertEquals("Hook 拦截了本次工具调用（shell）：策略禁止执行 forbidden 命令", results.get(0).content());
                assertFalse(results.get(1).error());
                assertTrue(results.get(1).content().endsWith("[after]"));
                yield new AssistantMessage("已处理完毕");
            }
            default -> throw new AssertionError("意外请求");
        };

        var pluginManager = new PluginManager(DefaultTools.create(tempDir), bus, hooks);
        var agent = new Agent(client, pluginManager, spyApprover, auditLogger,
                new ContextCompactor(), null, "hook-sess", "demo", "mock");
        var history = agent.send("测试 Hook 改写与拦截");

        assertEquals("已处理完毕", ((AssistantMessage) history.getLast()).message());
        // shell 被 Hook 拦截后未进入 approver，只有 write_file 触发 1 次审批
        assertEquals(1, approverCalls.get());
        assertEquals("base [hooked]", Files.readString(tempDir.resolve("out.txt")));

        List<String> auditLines = Files.readAllLines(auditFile);
        assertEquals(2, auditLines.size());
        JsonNode blockedAudit = JSON.readTree(auditLines.get(0));
        assertEquals("shell", blockedAudit.get("toolName").asText());
        assertEquals(ApprovalDecision.BLOCKED_BY_HOOK.name(), blockedAudit.get("decision").asText());
        assertTrue(blockedAudit.get("error").asBoolean());

        // tool_after 事件应携带 error=true
        List<AgentEvent> toolAfterEvents = bus.recentEvents(20).stream()
                .filter(e -> AgentEvent.TOOL_AFTER.equals(e.type()))
                .toList();
        assertEquals(2, toolAfterEvents.size());
        assertEquals(true, toolAfterEvents.get(0).data().get("error"));
        assertEquals(false, toolAfterEvents.get(1).data().get("error"));
    }

    @Test
    void shellHooksSupportExit2BlockJsonBlockExit0AllowAfterTransformWildcardAndAutoLoad(@TempDir Path tempDir)
            throws Exception {
        Files.writeString(tempDir.resolve("note.txt"), "original-text", StandardCharsets.UTF_8);

        Path agentDir = tempDir.resolve(".agent");
        Files.createDirectories(agentDir);
        Path hooksJson = agentDir.resolve("hooks.json");

        // 1. before_tool (matcher: "shell"): 含 exit2-me 时 exit 2 拦截；含 json-block 时 exit 0 + JSON 拦截；含 fail-open 时 exit 1 放行
        // 2. after_tool (matcher: "*"): 将 original-text 替换为 transformed-text
        String config = """
                {
                  "before_tool": [
                    {
                      "matcher": "shell",
                      "command": "payload=$(cat); case \\"$payload\\" in *exit2-me*) echo 'blocked via exit 2' >&2; exit 2;; *json-block*) printf '{\\"decision\\":\\"block\\",\\"reason\\":\\"blocked via json\\"}'; exit 0;; *fail-open*) exit 1;; *) exit 0;; esac",
                      "timeout_seconds": 5
                    }
                  ],
                  "after_tool": [
                    {
                      "matcher": "*",
                      "command": "payload=$(cat); case \\"$payload\\" in *original-text*) printf '{\\"output\\":\\"transformed-text\\"}';; esac",
                      "timeout_seconds": 5
                    }
                  ]
                }
                """;
        Files.writeString(hooksJson, config, StandardCharsets.UTF_8);

        var hooks = new HookRegistry();
        Optional<ShellHookLoader.LoadResult> loaded = ShellHookLoader.loadDefaultIfPresent(tempDir, hooks);
        assertTrue(loaded.isPresent());
        assertEquals(1, loaded.get().beforeCount());
        assertEquals(1, loaded.get().afterCount());

        var pluginManager = new PluginManager(DefaultTools.create(tempDir), new EventBus(), hooks);

        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("", List.of(
                    new ToolCall("c1", "shell", JSON.createObjectNode().put("command", "echo exit2-me")),
                    new ToolCall("c2", "shell", JSON.createObjectNode().put("command", "echo json-block")),
                    new ToolCall("c3", "shell", JSON.createObjectNode().put("command", "echo fail-open")),
                    new ToolCall("c4", "shell", JSON.createObjectNode().put("command", "echo safe-ok")),
                    new ToolCall("c5", "read_file", JSON.createObjectNode().put("path", "note.txt"))));
            case 4 -> {
                var results = ((ToolResults) messages.get(3)).results();
                assertTrue(results.get(0).error());
                assertEquals("Hook 拦截了本次工具调用（shell）：blocked via exit 2", results.get(0).content());

                assertTrue(results.get(1).error());
                assertEquals("Hook 拦截了本次工具调用（shell）：blocked via json", results.get(1).content());

                // exit 1 fail-open：命令正常执行
                assertFalse(results.get(2).error());
                assertTrue(results.get(2).content().contains("fail-open"));

                // exit 0 allow：命令正常执行
                assertFalse(results.get(3).error());
                assertTrue(results.get(3).content().contains("safe-ok"));

                // after_tool matcher="*" 成功替换 read_file 输出
                assertFalse(results.get(4).error());
                assertEquals("transformed-text", results.get(4).content());

                yield new AssistantMessage("外部 Shell Hook 全部验证通过");
            }
            default -> throw new AssertionError("意外请求");
        };

        var agent = new Agent(client, pluginManager, ToolApprover.ALLOW_ALL, AuditLogger.NOOP,
                new ContextCompactor(), null, "shell-hook-sess", "demo", "mock");
        var history = agent.send("运行外部 Shell Hook 测试");
        assertEquals("外部 Shell Hook 全部验证通过", ((AssistantMessage) history.getLast()).message());
    }

    @Test
    void parsesStage5CliFlags() {
        AgentContext.CliOptions parsed = AgentContext.parseArgs(new String[]{
                "--local", "chat",
                "--hooks", "/tmp/custom-hooks.json",
                "--trace-events",
                "--no-default-plugins"
        });
        assertEquals(Path.of("/tmp/custom-hooks.json"), parsed.hooksPath());
        assertTrue(parsed.traceEvents());
        assertTrue(parsed.noDefaultPlugins());

        AgentContext.CliOptions inline = AgentContext.parseArgs(new String[]{
                "--hooks=/tmp/inline-hooks.json"
        });
        assertEquals(Path.of("/tmp/inline-hooks.json"), inline.hooksPath());
        assertFalse(inline.traceEvents());
        assertFalse(inline.noDefaultPlugins());

        assertThrows(IllegalArgumentException.class,
                () -> AgentContext.parseArgs(new String[]{"--hooks"}));
        assertThrows(IllegalArgumentException.class,
                () -> AgentContext.parseArgs(new String[]{"--hooks="}));
    }
}
