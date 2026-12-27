package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.DefaultTools;
import io.github.x03b5.agent.tools.ToolRisk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 覆盖第三阶段权限审批机制：只读自动放行、默认 fail-closed、ALLOW_ONCE、ALLOW_SESSION（含 reset）与 DENY。 */
class ApprovalTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void readOnlyToolsDoNotTriggerApprover(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("a.txt"), "hello");
        AtomicInteger approvalCalls = new AtomicInteger();
        ToolApprover spy = req -> {
            approvalCalls.incrementAndGet();
            return ApprovalDecision.DENY;
        };

        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("", List.of(
                    new ToolCall("1", "runtime_version", JSON.createObjectNode()),
                    new ToolCall("2", "list_files", JSON.createObjectNode()),
                    new ToolCall("3", "read_file", JSON.createObjectNode().put("path", "a.txt"))));
            case 4 -> {
                var results = ((ToolResults) messages.get(3)).results();
                assertTrue(results.stream().noneMatch(ToolResult::error));
                yield new AssistantMessage("只读全部成功");
            }
            default -> throw new AssertionError("意外请求");
        };

        var agent = new Agent(client, DefaultTools.create(tempDir), spy);
        var history = agent.send("读取信息");
        assertEquals("只读全部成功", ((AssistantMessage) history.getLast()).message());
        assertEquals(0, approvalCalls.get(), "只读工具不应触发审批");
    }

    @Test
    void defaultApproverFailsClosedForWriteAndExec(@TempDir Path tempDir) throws Exception {
        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("", List.of(
                    new ToolCall("1", "write_file", JSON.createObjectNode().put("path", "x.txt").put("content", "hi")),
                    new ToolCall("2", "shell", JSON.createObjectNode().put("command", "touch ran.txt"))));
            case 4 -> {
                var results = ((ToolResults) messages.get(3)).results();
                assertTrue(results.stream().allMatch(ToolResult::error));
                assertEquals("用户拒绝了本次工具调用（write_file）", results.get(0).content());
                assertEquals("用户拒绝了本次工具调用（shell）", results.get(1).content());
                yield new AssistantMessage("均已拒绝");
            }
            default -> throw new AssertionError("意外请求");
        };

        // 不传 approver 时默认 fail-closed
        var agent = new Agent(client, DefaultTools.create(tempDir));
        var history = agent.send("写入并执行");
        assertEquals("均已拒绝", ((AssistantMessage) history.getLast()).message());
        assertFalse(Files.exists(tempDir.resolve("x.txt")));
        assertFalse(Files.exists(tempDir.resolve("ran.txt")));
    }

    @Test
    void allowOncePromptsOnEveryCall(@TempDir Path tempDir) throws Exception {
        var requests = new ArrayList<ApprovalRequest>();
        ToolApprover approver = req -> {
            requests.add(req);
            return ApprovalDecision.ALLOW_ONCE;
        };

        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("", List.of(
                    new ToolCall("1", "write_file", JSON.createObjectNode().put("path", "1.txt").put("content", "one"))));
            case 4 -> new AssistantMessage("", List.of(
                    new ToolCall("2", "write_file", JSON.createObjectNode().put("path", "2.txt").put("content", "two"))));
            case 6 -> new AssistantMessage("两次都写入成功");
            default -> throw new AssertionError("意外请求");
        };

        var agent = new Agent(client, DefaultTools.create(tempDir), approver);
        agent.send("写两个文件");
        assertEquals(2, requests.size());
        assertEquals(ToolRisk.WRITE, requests.get(0).risk());
        assertTrue(requests.get(0).summary().contains("1.txt"));
        assertEquals("one", Files.readString(tempDir.resolve("1.txt")));
        assertEquals("two", Files.readString(tempDir.resolve("2.txt")));
    }

    @Test
    void allowSessionSkipsRepeatPromptsForSameToolUntilReset(@TempDir Path tempDir) throws Exception {
        var promptedTools = new ArrayList<String>();
        ToolApprover approver = req -> {
            promptedTools.add(req.toolName());
            return ApprovalDecision.ALLOW_SESSION;
        };

        AtomicInteger turn = new AtomicInteger();
        LlmClient client = (messages, tools) -> {
            if (messages.getLast() instanceof ToolResults) {
                return new AssistantMessage("完成");
            }
            int t = turn.incrementAndGet();
            return switch (t) {
                case 1 -> new AssistantMessage("", List.of(
                        new ToolCall("w1", "write_file", JSON.createObjectNode().put("path", "f.txt").put("content", "v1")),
                        new ToolCall("w2", "write_file", JSON.createObjectNode().put("path", "f.txt").put("content", "v2"))));
                case 2 -> new AssistantMessage("", List.of(
                        new ToolCall("e1", "edit_file", JSON.createObjectNode()
                                .put("path", "f.txt").put("old_text", "v2").put("new_text", "v3"))));
                case 3 -> new AssistantMessage("", List.of(
                        new ToolCall("w3", "write_file", JSON.createObjectNode().put("path", "f.txt").put("content", "v4"))));
                default -> throw new AssertionError("意外请求");
            };
        };

        var agent = new Agent(client, DefaultTools.create(tempDir), approver);
        agent.send("第一轮写入两次");
        assertEquals(List.of("write_file"), promptedTools);
        assertEquals("v2", Files.readString(tempDir.resolve("f.txt")));

        // 不同工具 edit_file 仍需单独审批
        agent.send("第二轮编辑");
        assertEquals(List.of("write_file", "edit_file"), promptedTools);
        assertEquals("v3", Files.readString(tempDir.resolve("f.txt")));

        // reset 后会清空会话授权，write_file 需重新审批
        agent.reset();
        agent.send("重置后再写入");
        assertEquals(List.of("write_file", "edit_file", "write_file"), promptedTools);
        assertEquals("v4", Files.readString(tempDir.resolve("f.txt")));
    }

    @Test
    void denyPreventsSideEffectAndFeedsErrorBackToModel(@TempDir Path tempDir) throws Exception {
        Path existing = tempDir.resolve("keep.txt");
        Files.writeString(existing, "original");

        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("", List.of(
                    new ToolCall("e1", "edit_file", JSON.createObjectNode()
                            .put("path", "keep.txt").put("old_text", "original").put("new_text", "changed"))));
            case 4 -> {
                ToolResult res = ((ToolResults) messages.get(3)).results().getFirst();
                assertTrue(res.error());
                assertEquals("用户拒绝了本次工具调用（edit_file）", res.content());
                yield new AssistantMessage("好的，已尊重你的决定，未修改 keep.txt。");
            }
            default -> throw new AssertionError("意外请求");
        };

        var agent = new Agent(client, DefaultTools.create(tempDir), req -> ApprovalDecision.DENY);
        var history = agent.send("帮我改 keep.txt");
        assertEquals("好的，已尊重你的决定，未修改 keep.txt。", ((AssistantMessage) history.getLast()).message());
        assertEquals("original", Files.readString(existing), "被拒绝的工具不得产生副作用");
    }

    @Test
    void parsesInteractiveApprovalAnswers() {
        assertEquals(ApprovalDecision.ALLOW_ONCE, AgentContext.parseApprovalDecision("y"));
        assertEquals(ApprovalDecision.ALLOW_ONCE, AgentContext.parseApprovalDecision(" YES "));
        assertEquals(ApprovalDecision.ALLOW_SESSION, AgentContext.parseApprovalDecision("a"));
        assertEquals(ApprovalDecision.ALLOW_SESSION, AgentContext.parseApprovalDecision("Always"));
        assertEquals(ApprovalDecision.DENY, AgentContext.parseApprovalDecision("n"));
        assertEquals(ApprovalDecision.DENY, AgentContext.parseApprovalDecision(""));
        assertEquals(ApprovalDecision.DENY, AgentContext.parseApprovalDecision(null));
        assertEquals(ApprovalDecision.DENY, AgentContext.parseApprovalDecision("invalid"));
    }
}
