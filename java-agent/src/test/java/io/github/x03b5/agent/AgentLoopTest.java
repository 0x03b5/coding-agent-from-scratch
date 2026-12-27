package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.RuntimeVersionTool;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AgentLoopTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void keepsSuccessfulTurnsUntilReset() throws Exception {
        Agent agent = new Agent((messages, tools) -> {
            assertTrue(tools.isEmpty());
            return new AssistantMessage("你好");
        }, List.of());
        assertEquals(new AssistantMessage("你好"), agent.send("第一次").get(2));
        var history = agent.send("第二次");
        assertEquals(5, history.size());
        assertEquals(new UserMessage("第一次"), history.get(1));
        assertEquals(new UserMessage("第二次"), history.get(3));
        agent.reset();
        assertEquals(3, agent.send("重新开始").size());
        assertThrows(IllegalArgumentException.class, () -> agent.send(" "));
    }

    @Test
    void returnsEachToolFailureToTheModelSoItCanCorrectTheCall() throws Exception {
        LlmClient client = (messages, tools) -> switch (messages.size()) {
            case 2 -> new AssistantMessage("", List.of(
                    new ToolCall("1", "missing", JSON.createObjectNode()),
                    new ToolCall("2", "runtime_version", JSON.createObjectNode().put("unexpected", true))));
            case 4 -> {
                var results = ((ToolResults) messages.get(3)).results();
                assertEquals(List.of("1", "2"), results.stream().map(ToolResult::toolUseId).toList());
                assertTrue(results.stream().allMatch(ToolResult::error));
                yield new AssistantMessage("", List.of(versionCall()));
            }
            case 6 -> {
                var version = ((ToolResults) messages.get(5)).results().getFirst();
                assertFalse(version.error());
                assertEquals(Runtime.version().toString(), version.content());
                yield new AssistantMessage("已查到版本");
            }
            default -> throw new AssertionError("意外的模型请求");
        };
        assertEquals(7, new Agent(client, List.of(new RuntimeVersionTool())).send("Java 版本").size());
    }

    @Test
    void stopsWhenModelKeepsCallingTools() {
        assertEquals(12, AgentLoop.MAX_STEPS);
        AtomicInteger requests = new AtomicInteger();
        Agent agent = new Agent((messages, tools) -> {
            requests.incrementAndGet();
            return new AssistantMessage("", List.of(versionCall()));
        }, List.of(new RuntimeVersionTool()));
        assertThrows(IllegalStateException.class, () -> agent.send("一直调用"));
        assertEquals(AgentLoop.MAX_STEPS, requests.get());
    }

    @Test
    void modelFailureIsNotTreatedAsAToolFailure() {
        Agent agent = new Agent((messages, tools) -> { throw new IOException("timeout"); }, List.of());
        assertThrows(IOException.class, () -> agent.send("你好"));
    }

    private ToolCall versionCall() {
        return new ToolCall("3", "runtime_version", JSON.createObjectNode());
    }
}
