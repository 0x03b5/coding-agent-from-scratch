package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.dto.AnthropicMessages;
import io.github.x03b5.agent.dto.ChatCompletions;
import io.github.x03b5.agent.dto.Responses;
import io.github.x03b5.agent.tools.RuntimeVersionTool;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 直接对协议对象和单次流状态做测试，不需要 HTTP 或模型。 */
class ProtocolConversionTest {
    @Test
    void requestFactoriesTranslateOneHistoryIntoThreeWireFormats() throws IOException {
        // 同一轮两次调用。没有供应商回放快照时，三个工厂都要能重建调用和结果。
        var calls = List.of(ToolCall.fromJson("a", "lookup", "{}"), ToolCall.fromJson("b", "lookup", "{}"));
        List<Message> messages = List.of(new SystemMessage("指令"), new UserMessage("查询"),
                new AssistantMessage("", calls), new ToolResults(List.of(
                        new ToolResult("a", "ok", false), new ToolResult("b", "failed", true))));

        var chat = ChatCompletions.Request.from("model", messages, List.of(new RuntimeVersionTool()), true);
        assertEquals(List.of("system", "user", "assistant", "tool", "tool"),
                chat.messages().stream().map(ChatCompletions.ChatMessage::role).toList());
        assertEquals("b", chat.messages().get(4).toolCallId());
        assertEquals("runtime_version", chat.tools().get(0).function().name());

        var responses = Responses.Request.from("model", messages, List.of(), false);
        assertEquals("指令", responses.instructions());
        assertEquals("b", assertInstanceOf(Responses.FunctionCall.class, responses.input().get(2)).callId());
        assertEquals("b", assertInstanceOf(Responses.FunctionOutput.class, responses.input().get(4)).callId());

        var anthropic = AnthropicMessages.Request.from("model", messages, List.of(), true);
        assertEquals("指令", anthropic.system());
        assertEquals(3, anthropic.messages().size());
        var batch = assertInstanceOf(AnthropicMessages.BlockMessage.class, anthropic.messages().get(2));
        assertEquals(List.of(new AnthropicMessages.Result("a", "ok", false),
                new AnthropicMessages.Result("b", "failed", true)), batch.content());
    }

    @Test
    void chatWaitsForDoneEvenAfterFinishReasonAndUsage() throws IOException {
        var pieces = new ArrayList<String>();
        var stream = new ChatStreamAccumulator(pieces::add);
        var delta = new ChatCompletions.Delta("你好", null, null);
        var choice = new ChatCompletions.ChunkChoice(0, delta, "stop");
        stream.accept(new ChatCompletions.Chunk(List.of(choice), null, null));
        stream.accept(new ChatCompletions.Chunk(List.of(), new ChatCompletions.Usage(5, 2, 7), null));
        assertEquals(List.of("你好"), pieces);
        assertFalse(stream.isCompleted());
        assertThrows(IOException.class, stream::finish);
        stream.onDone();
        assertTrue(stream.isCompleted());
        assertEquals(new AssistantMessage("你好"), stream.finish());
    }

    @Test
    void completedSnapshotAndNonStreamingReplyShareConversion() throws IOException {
        var part = new Responses.Part("output_text", "回答", null, List.of());
        var message = new Responses.OutputMessage("message", "msg", "completed", "assistant", null, List.of(part));
        var response = new Responses.Response("id", "model", "completed", List.of(message), null, null);
        var pieces = new ArrayList<String>();
        var stream = new ResponsesStreamAccumulator(pieces::add);
        stream.accept(new Responses.Event("response.completed", null, response, null));
        assertTrue(stream.isCompleted());
        assertEquals(response.toAssistantMessage(), stream.finish());
        assertEquals(List.of("回答"), pieces);
    }

    @Test
    void invalidArgumentsAndMismatchedContentBlocksCannotBecomeActions() throws IOException {
        assertThrows(IOException.class, () -> ToolCall.fromJson("c", "lookup", "{}{}"));
        var stream = new AnthropicStreamAccumulator(s -> fail("工具参数不能作为可见文本输出"));
        var use = new AnthropicMessages.ToolUse("id", "lookup", HttpLlmClient.JSON.createObjectNode());
        stream.accept(new AnthropicMessages.Event("content_block_start", null, 0, use, null, null, null));
        var delta = new AnthropicMessages.Delta("text_delta", "unexpected", null, null, null, null);
        assertThrows(IOException.class, () -> stream.accept(new AnthropicMessages.Event(
                "content_block_delta", null, 0, null, delta, null, null)));
        assertThrows(IOException.class, stream::onDone);
        assertThrows(IOException.class, stream::finish);
    }
}
