package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.DefaultTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 Stage 4 会话持久化：保存/加载/列举/最新查找、跨实例恢复、失败回滚不污染磁盘、
 * 切换会话清空授权、sessionId 路径穿越防护与 CLI 参数解析。
 */
class SessionStoreTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rejectsPathTraversalAndInvalidSessionIds() {
        for (String bad : List.of("", "   ", ".", "..", "../evil", "a/b", "a\\b", "foo..bar", "has space", "a".repeat(65))) {
            assertThrows(IllegalArgumentException.class, () -> SessionStore.validateSessionId(bad), "应拒绝: " + bad);
        }
        assertThrows(IllegalArgumentException.class, () -> SessionStore.validateSessionId(null));

        assertEquals("session_1.0-alpha", SessionStore.validateSessionId("session_1.0-alpha"));
        String generated = SessionStore.generateSessionId();
        assertEquals(generated, SessionStore.validateSessionId(generated));
        assertTrue(generated.matches("^\\d{8}-\\d{6}-[0-9a-f]{4}$"), generated);
    }

    @Test
    void savesLoadsListsAndFindsLatestSessionSortedNewestFirst(@TempDir Path tempDir) throws Exception {
        var store = new SessionStore(tempDir.resolve("sessions"));
        assertTrue(store.list().isEmpty());
        assertTrue(store.findLatest().isEmpty());

        var older = new SessionRecord(
                SessionRecord.CURRENT_VERSION,
                "sess-old",
                "chat",
                "local/qwen4",
                "2026-12-27T08:00:00Z",
                "2026-12-27T08:05:00Z",
                List.of(new SystemMessage("sys"), new UserMessage("hi"), new AssistantMessage("hello", List.of(), null, Usage.of(10, 5), 12)),
                new SessionUsage(1, 10, 5, 15, 12),
                0);
        var newer = new SessionRecord(
                SessionRecord.CURRENT_VERSION,
                "sess-new",
                "anthropic",
                "claude-test",
                "2026-12-27T09:00:00Z",
                "2026-12-27T09:10:00Z",
                List.of(
                        new SystemMessage("sys"),
                        new UserMessage("check"),
                        new AssistantMessage("checking", List.of(
                                new ToolCall("c1", "read_file", JSON.createObjectNode().put("path", "README.md"))),
                                null, Usage.of(20, 8), 15),
                        new ToolResults(List.of(new ToolResult("c1", "1: hi", false))),
                        new AssistantMessage("done", List.of(), null, Usage.of(30, 12), 20)),
                new SessionUsage(2, 50, 20, 70, 35),
                1);

        Path oldPath = store.save(older);
        Path newPath = store.save(newer);
        assertTrue(Files.exists(oldPath));
        assertTrue(Files.exists(newPath));

        // 写入一个损坏的 JSON，确保 list()/findLatest() 跳过而不崩，显式 load 报错
        Files.writeString(store.directory().resolve("corrupt.json"), "{not-valid", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> store.load("corrupt"));

        Optional<SessionRecord> loadedNew = store.load("sess-new");
        assertTrue(loadedNew.isPresent());
        assertEquals(newer, loadedNew.get());

        Optional<SessionRecord> latest = store.findLatest();
        assertTrue(latest.isPresent());
        assertEquals("sess-new", latest.get().sessionId());

        List<SessionSummary> summaries = store.list();
        assertEquals(List.of("sess-new", "sess-old"), summaries.stream().map(SessionSummary::sessionId).toList());
        assertEquals(5, summaries.getFirst().messageCount());
        assertEquals(70, summaries.getFirst().totalTokens());
        assertEquals(1, summaries.getFirst().compactions());
    }

    @Test
    void resumesSessionAcrossAgentInstancesWithToolHistoryAndClearsSessionApprovals(@TempDir Path tempDir) throws Exception {
        Path ws = tempDir.resolve("ws");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("a.txt"), "hello", StandardCharsets.UTF_8);
        var store = new SessionStore(tempDir.resolve("sessions"));

        AtomicInteger approvalPrompts = new AtomicInteger();
        ToolApprover alwaysAllowApprover = req -> {
            approvalPrompts.incrementAndGet();
            return ApprovalDecision.ALLOW_SESSION;
        };

        AtomicInteger turnStep = new AtomicInteger();
        LlmClient client = (messages, tools) -> switch (turnStep.incrementAndGet()) {
            case 1 -> new AssistantMessage("读取并写入", List.of(
                    new ToolCall("t1", "read_file", JSON.createObjectNode().put("path", "a.txt")),
                    new ToolCall("t2", "write_file", JSON.createObjectNode().put("path", "b.txt").put("content", "ok"))),
                    null, Usage.of(40, 20), 10);
            case 2 -> new AssistantMessage("首轮完成", List.of(), null, Usage.of(60, 15), 12);
            case 3 -> new AssistantMessage("续接写入", List.of(
                    new ToolCall("t3", "write_file", JSON.createObjectNode().put("path", "c.txt").put("content", "ok2"))),
                    null, Usage.of(80, 18), 11);
            case 4 -> new AssistantMessage("第二轮完成", List.of(), null, Usage.of(90, 22), 14);
            default -> throw new AssertionError("意外调用");
        };

        var agent1 = new Agent(
                client, DefaultTools.create(ws), alwaysAllowApprover, AuditLogger.NOOP,
                new ContextCompactor(), store, "cross-inst", "chat", "local/qwen4");
        agent1.send("读 a.txt 并写 b.txt");
        assertEquals(1, approvalPrompts.get());
        assertEquals(new SessionUsage(2, 100, 35, 135, 22), agent1.usage());

        // 模拟同一实例先获批 ALLOW_SESSION，再通过 loadSession 恢复/切换会话时必须清空授权
        assertTrue(agent1.loadSession("cross-inst"));
        agent1.send("再写 c.txt");
        assertEquals(2, approvalPrompts.get(), "加载会话后必须清空旧的 ALLOW_SESSION 授权并重新审批");

        // 全新 Agent 实例跨进程式恢复
        var agent2 = new Agent(
                client, DefaultTools.create(ws), ToolApprover.DENY_ALL, AuditLogger.NOOP,
                new ContextCompactor(), store, "fresh", "chat", "local/qwen4");
        assertTrue(agent2.loadSession("cross-inst"));
        assertEquals("cross-inst", agent2.sessionId());
        assertEquals(agent1.history().size(), agent2.history().size());
        assertEquals(agent1.usage(), agent2.usage());
        assertTrue(agent2.history().stream().anyMatch(m -> m instanceof ToolResults));
        assertFalse(agent2.loadSession("does-not-exist"));
    }

    @Test
    void failedTurnRollsBackMemoryAndDoesNotOverwriteSavedSessionOnDisk(@TempDir Path tempDir) throws Exception {
        var store = new SessionStore(tempDir.resolve("sessions"));
        AtomicInteger calls = new AtomicInteger();
        LlmClient client = (messages, tools) -> {
            if (calls.incrementAndGet() == 1) {
                return new AssistantMessage("第一轮成功", List.of(), null, Usage.of(30, 10), 15);
            }
            throw new IOException("模拟网络中断");
        };

        var agent = new Agent(
                client, List.of(), ToolApprover.DENY_ALL, AuditLogger.NOOP,
                new ContextCompactor(), store, "rollback-test", "chat", "local/qwen4");
        agent.send("第一问");

        Path savedFile = store.sessionFile("rollback-test");
        String diskSnapshotBeforeFailure = Files.readString(savedFile, StandardCharsets.UTF_8);
        int historySizeBefore = agent.history().size();
        SessionUsage usageBefore = agent.usage();

        assertThrows(IOException.class, () -> agent.send("会失败的第二问"));

        assertEquals(historySizeBefore, agent.history().size());
        assertEquals(usageBefore, agent.usage());
        assertEquals(diskSnapshotBeforeFailure, Files.readString(savedFile, StandardCharsets.UTF_8),
                "失败轮次不得覆写或污染磁盘上已保存的会话文件");
    }

    @Test
    void parsesStage4CliFlags() {
        AgentContext.CliOptions parsed = AgentContext.parseArgs(new String[]{
                "--local", "chat",
                "--session", "work-01",
                "--session-dir", "/tmp/my-sessions",
                "--resume",
                "--max-context-tokens", "16384"
        });
        assertEquals("work-01", parsed.sessionId());
        assertEquals(Path.of("/tmp/my-sessions"), parsed.sessionDir());
        assertTrue(parsed.resume());
        assertEquals(16384, parsed.maxContextTokens());

        AgentContext.CliOptions inline = AgentContext.parseArgs(new String[]{
                "--session=work-02", "--session-dir=/tmp/s2", "--max-context-tokens=8192"
        });
        assertEquals("work-02", inline.sessionId());
        assertEquals(Path.of("/tmp/s2"), inline.sessionDir());
        assertEquals(8192, inline.maxContextTokens());

        assertThrows(IllegalArgumentException.class,
                () -> AgentContext.parseArgs(new String[]{"--session", "../escape"}));
        assertThrows(IllegalArgumentException.class,
                () -> AgentContext.parseArgs(new String[]{"--max-context-tokens", "0"}));
    }
}
