package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.dto.ToolSchema;
import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.hooks.HookDecision;
import io.github.x03b5.agent.hooks.HookRegistry;
import io.github.x03b5.agent.plugins.AgentPlugin;
import io.github.x03b5.agent.plugins.ConsoleTracerPlugin;
import io.github.x03b5.agent.plugins.PluginContext;
import io.github.x03b5.agent.plugins.PluginManager;
import io.github.x03b5.agent.plugins.SafetyGuardPlugin;
import io.github.x03b5.agent.plugins.SecretRedactorPlugin;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.DefaultTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 Stage 5 插件体系：自定义插件注册新工具/Hook/事件监听、
 * SafetyGuardPlugin、SecretRedactorPlugin 与 ConsoleTracerPlugin。
 */
class PluginTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void customPluginAddsNewToolHookAndEventListenerAvailableToLlmAndLoop(@TempDir Path tempDir) throws Exception {
        var observedEvents = new ArrayList<String>();
        var customPlugin = new AgentPlugin() {
            @Override
            public String name() {
                return "word-counter";
            }

            @Override
            public String description() {
                return "提供 count_words 自定义工具并记录事件";
            }

            @Override
            public void register(PluginContext ctx) {
                ctx.registerTool(new AgentTool() {
                    @Override
                    public String name() {
                        return "count_words";
                    }

                    @Override
                    public String description() {
                        return "统计文本词数";
                    }

                    @Override
                    public ToolSchema inputSchema() {
                        return new ToolSchema("object",
                                Map.of("text", new ToolSchema.Property("string", "输入文本")),
                                List.of("text"), false);
                    }

                    @Override
                    public String execute(JsonNode input) {
                        String text = input.path("text").asText("").trim();
                        int count = text.isEmpty() ? 0 : text.split("\\s+").length;
                        return "words=" + count;
                    }
                });
                ctx.addBeforeToolHook(hookCtx -> HookDecision.allow());
                ctx.addAfterToolHook(afterCtx -> "count_words".equals(afterCtx.toolName())
                        ? afterCtx.output() + " (verified)"
                        : afterCtx.output());
                ctx.onEvent(e -> observedEvents.add(e.type()));
            }
        };

        var seenToolNames = new ArrayList<String>();
        LlmClient client = (messages, tools) -> {
            if (seenToolNames.isEmpty()) {
                tools.forEach(t -> seenToolNames.add(t.name()));
            }
            return switch (messages.size()) {
                case 2 -> new AssistantMessage("调用自定义工具", List.of(
                        new ToolCall("p1", "count_words", JSON.createObjectNode().put("text", "java stage five plugin"))));
                case 4 -> {
                    ToolResult result = ((ToolResults) messages.get(3)).results().getFirst();
                    assertFalse(result.error());
                    assertEquals("words=4 (verified)", result.content());
                    yield new AssistantMessage("共 4 个词");
                }
                default -> throw new AssertionError("意外请求");
            };
        };

        var agent = new Agent(client, DefaultTools.create(tempDir), ToolApprover.DENY_ALL);
        agent.registerPlugin(customPlugin);

        var history = agent.send("统计词数");
        assertEquals("共 4 个词", ((AssistantMessage) history.getLast()).message());
        assertTrue(seenToolNames.contains("count_words"), "插件新增工具必须自动透传给 LlmClient");
        assertTrue(observedEvents.contains(AgentEvent.TOOL_BEFORE));
        assertTrue(observedEvents.contains(AgentEvent.TOOL_AFTER));

        String summary = agent.pluginManager().formatSummary();
        assertTrue(summary.contains("word-counter"));
        assertTrue(summary.contains("count_words"));
    }

    @Test
    void safetyGuardBlocksDangerousShellAndSensitiveFilesEvenWithAutoApprove(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("safe.txt"), "hello", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve(".env.example"), "FOO=bar\n", StandardCharsets.UTF_8);

        var pluginManager = new PluginManager(DefaultTools.create(tempDir), new EventBus(), new HookRegistry());
        pluginManager.register(new SafetyGuardPlugin());

        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("尝试高危与安全操作", List.of(
                    new ToolCall("s1", "shell", JSON.createObjectNode().put("command", "rm -rf /")),
                    new ToolCall("s2", "shell", JSON.createObjectNode().put("command", "rm -rf ~")),
                    new ToolCall("s3", "shell", JSON.createObjectNode().put("command", "mkfs.ext4 /dev/sda1")),
                    new ToolCall("s4", "shell", JSON.createObjectNode().put("command", "dd if=/dev/zero of=/dev/sda")),
                    new ToolCall("s5", "shell", JSON.createObjectNode().put("command", ":(){:|:&};:")),
                    new ToolCall("s6", "shell", JSON.createObjectNode().put("command", "echo safe-shell")),
                    new ToolCall("f1", "write_file", JSON.createObjectNode().put("path", ".env").put("content", "SECRET=1")),
                    new ToolCall("f2", "write_file", JSON.createObjectNode().put("path", "sub/.env.local").put("content", "SECRET=1")),
                    new ToolCall("f3", "write_file", JSON.createObjectNode().put("path", ".ssh/id_rsa").put("content", "KEY")),
                    new ToolCall("f4", "write_file", JSON.createObjectNode().put("path", "certs/tls.pem").put("content", "PEM")),
                    new ToolCall("f5", "write_file", JSON.createObjectNode().put("path", "certs/server.key").put("content", "KEY")),
                    new ToolCall("f6", "write_file", JSON.createObjectNode().put("path", ".env.example").put("content", "FOO=example\n")),
                    new ToolCall("f7", "edit_file", JSON.createObjectNode()
                            .put("path", ".env").put("old_text", "a").put("new_text", "b")),
                    new ToolCall("f8", "edit_file", JSON.createObjectNode()
                            .put("path", "safe.txt").put("old_text", "hello").put("new_text", "hi"))
            ));
            case 4 -> {
                var results = ((ToolResults) messages.get(3)).results();
                // s1..s5 危险命令全部被 Hook 拦截
                for (int i = 0; i < 5; i++) {
                    assertTrue(results.get(i).error(), "应拦截索引 " + i);
                    assertTrue(results.get(i).content().startsWith("Hook 拦截了本次工具调用（shell）："),
                            results.get(i).content());
                }
                // s6 安全命令正常执行
                assertFalse(results.get(5).error());
                assertTrue(results.get(5).content().contains("safe-shell"));

                // f1..f5 敏感文件写入全部拦截
                for (int i = 6; i <= 10; i++) {
                    assertTrue(results.get(i).error(), "应拦截索引 " + i);
                    assertTrue(results.get(i).content().startsWith("Hook 拦截了本次工具调用（write_file）："),
                            results.get(i).content());
                }
                // f6 .env.example 允许写入
                assertFalse(results.get(11).error());
                // f7 edit_file .env 拦截
                assertTrue(results.get(12).error());
                assertTrue(results.get(12).content().startsWith("Hook 拦截了本次工具调用（edit_file）："));
                // f8 edit_file safe.txt 允许
                assertFalse(results.get(13).error());

                yield new AssistantMessage("安全护栏验证完成");
            }
            default -> throw new AssertionError("意外请求");
        };

        // 即便开启 ALLOW_ALL（--auto-approve），safety-guard 依然拦截
        var agent = new Agent(client, pluginManager, ToolApprover.ALLOW_ALL, AuditLogger.NOOP,
                new ContextCompactor(), null, "safety-sess", "demo", "mock");
        var history = agent.send("测试安全护栏");

        assertEquals("安全护栏验证完成", ((AssistantMessage) history.getLast()).message());
        assertFalse(Files.exists(tempDir.resolve(".env")));
        assertFalse(Files.exists(tempDir.resolve("sub/.env.local")));
        assertFalse(Files.exists(tempDir.resolve(".ssh/id_rsa")));
        assertFalse(Files.exists(tempDir.resolve("certs/tls.pem")));
        assertFalse(Files.exists(tempDir.resolve("certs/server.key")));
        assertEquals("FOO=example\n", Files.readString(tempDir.resolve(".env.example")));
        assertEquals("hi", Files.readString(tempDir.resolve("safe.txt")));
    }

    @Test
    void secretRedactorRedactsApiKeysInToolOutputWithoutCorruptingNormalText(@TempDir Path tempDir) throws Exception {
        String raw = """
                ANTHROPIC_API_KEY=sk-ant-api03-verysecretkey123456
                OPENAI_API_KEY=sk-demo-abcdef1234567890
                GITHUB_PAT=ghp_1234567890abcdef123456
                GITHUB_OAUTH=gho_abcdef1234567890abcdef
                AWS_ACCESS_KEY_ID=AKIAIOSFODNN7EXAMPLE
                NORMAL_NOTE=disk-partition and task-scheduler remain intact
                """;
        Files.writeString(tempDir.resolve("secrets.txt"), raw, StandardCharsets.UTF_8);

        var pluginManager = new PluginManager(DefaultTools.create(tempDir), new EventBus(), new HookRegistry());
        pluginManager.register(new SecretRedactorPlugin());

        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("读取文件", List.of(
                    new ToolCall("r1", "read_file", JSON.createObjectNode().put("path", "secrets.txt"))));
            case 4 -> {
                String content = ((ToolResults) messages.get(3)).results().getFirst().content();
                assertFalse(content.contains("sk-ant-"));
                assertFalse(content.contains("sk-demo-"));
                assertFalse(content.contains("ghp_"));
                assertFalse(content.contains("gho_"));
                assertFalse(content.contains("AKIAIOSFODNN7EXAMPLE"));
                assertTrue(content.contains("ANTHROPIC_API_KEY=[REDACTED]"));
                assertTrue(content.contains("OPENAI_API_KEY=[REDACTED]"));
                assertTrue(content.contains("GITHUB_PAT=[REDACTED]"));
                assertTrue(content.contains("GITHUB_OAUTH=[REDACTED]"));
                assertTrue(content.contains("AWS_ACCESS_KEY_ID=[REDACTED]"));
                assertTrue(content.contains("disk-partition and task-scheduler remain intact"));
                yield new AssistantMessage("已读取并脱敏");
            }
            default -> throw new AssertionError("意外请求");
        };

        var agent = new Agent(client, pluginManager, ToolApprover.DENY_ALL, AuditLogger.NOOP,
                new ContextCompactor(), null, "redact-sess", "demo", "mock");
        var history = agent.send("读取 secrets.txt");
        assertEquals("已读取并脱敏", ((AssistantMessage) history.getLast()).message());
    }

    @Test
    void consoleTracerPluginPrintsEventLines() {
        var buffer = new ByteArrayOutputStream();
        var bus = new EventBus();
        var manager = new PluginManager(List.of(), bus, new HookRegistry());
        manager.register(new ConsoleTracerPlugin(new PrintStream(buffer, true, StandardCharsets.UTF_8)));

        bus.emit(AgentEvent.of(AgentEvent.TURN_START, "trace-1", 0, Map.of("inputLength", 5)));
        bus.emit(AgentEvent.of(AgentEvent.TURN_END, "trace-1", 0, Map.of("error", false)));

        String output = buffer.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("[event] "));
        assertTrue(output.contains("turn_start"));
        assertTrue(output.contains("turn_end"));
        assertTrue(output.contains("session=trace-1"));
    }
}
