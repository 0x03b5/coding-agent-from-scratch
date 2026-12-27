package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.DefaultTools;
import io.github.x03b5.agent.tools.ToolRisk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 覆盖生产可观测性能力：SessionUsage 统计/回滚/重置，以及 JsonlAuditLogger 结构化审计日志。 */
class ObservabilityTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void sessionUsageAccumulatesAcrossTurnsRollsBackOnFailureAndClearsOnReset() throws Exception {
        AtomicInteger call = new AtomicInteger();
        LlmClient client = (messages, tools) -> switch (call.incrementAndGet()) {
            case 1 -> new AssistantMessage("第一轮", List.of(), null, Usage.of(100, 40), 25);
            case 2 -> new AssistantMessage("第二轮", List.of(), null, Usage.of(150, 60), 35);
            case 3 -> throw new IOException("模拟失败");
            default -> throw new AssertionError("意外调用");
        };

        var agent = new Agent(client, List.of());
        assertEquals(SessionUsage.ZERO, agent.usage());

        agent.send("问题 1");
        assertEquals(new SessionUsage(1, 100, 40, 140, 25), agent.usage());

        agent.send("问题 2");
        assertEquals(new SessionUsage(2, 250, 100, 350, 60), agent.usage());
        assertTrue(agent.usage().format().contains("350 tokens"));

        // 失败轮次不污染已提交的会话统计
        assertThrows(IOException.class, () -> agent.send("会失败"));
        assertEquals(new SessionUsage(2, 250, 100, 350, 60), agent.usage());

        agent.reset();
        assertEquals(SessionUsage.ZERO, agent.usage());
    }

    @Test
    void jsonlAuditLoggerRecordsApprovedAndDeniedToolCalls(@TempDir Path tempDir) throws Exception {
        Path auditFile = tempDir.resolve("logs/audit.jsonl");
        var auditLogger = new JsonlAuditLogger(auditFile);

        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("", List.of(
                    new ToolCall("c1", "runtime_version", JSON.createObjectNode()),
                    new ToolCall("c2", "write_file", JSON.createObjectNode()
                            .put("path", "created.txt").put("content", "hello")),
                    new ToolCall("c3", "edit_file", JSON.createObjectNode()
                            .put("path", "created.txt").put("old_text", "hello").put("new_text", "bye"))));
            case 4 -> new AssistantMessage("已处理完毕", List.of(), null, Usage.of(80, 20), 15);
            default -> throw new AssertionError("意外调用");
        };

        ToolApprover approver = req -> req.toolName().equals("write_file")
                ? ApprovalDecision.ALLOW_ONCE : ApprovalDecision.DENY;

        var agent = new Agent(client, DefaultTools.create(tempDir), approver, auditLogger);
        agent.send("执行三个工具");

        List<String> lines = Files.readAllLines(auditFile);
        assertEquals(3, lines.size());

        JsonNode e1 = JSON.readTree(lines.get(0));
        assertEquals("runtime_version", e1.get("toolName").asText());
        assertEquals(ToolRisk.READ_ONLY.name(), e1.get("risk").asText());
        assertEquals(ApprovalDecision.ALLOW_ONCE.name(), e1.get("decision").asText());
        assertFalse(e1.get("error").asBoolean());
        assertFalse(e1.get("timestamp").asText().isBlank());

        JsonNode e2 = JSON.readTree(lines.get(1));
        assertEquals("write_file", e2.get("toolName").asText());
        assertEquals(ToolRisk.WRITE.name(), e2.get("risk").asText());
        assertEquals(ApprovalDecision.ALLOW_ONCE.name(), e2.get("decision").asText());
        assertFalse(e2.get("error").asBoolean());
        assertTrue(e2.get("summary").asText().contains("created.txt"));

        JsonNode e3 = JSON.readTree(lines.get(2));
        assertEquals("edit_file", e3.get("toolName").asText());
        assertEquals(ToolRisk.WRITE.name(), e3.get("risk").asText());
        assertEquals(ApprovalDecision.DENY.name(), e3.get("decision").asText());
        assertTrue(e3.get("error").asBoolean());

        assertEquals("hello", Files.readString(tempDir.resolve("created.txt")));
    }
}
