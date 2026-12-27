package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.AssistantMessage;
import io.github.x03b5.agent.dto.AnthropicMessages.*;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 按 start → delta → stop 还原内容块。message_delta 提供停止原因，message_stop 才确认本轮结束。 */
final class AnthropicStreamAccumulator implements StreamAccumulator<Event> {
    private final Consumer<String> onText;
    private final List<Block> blocks = new ArrayList<>();
    private final StringBuilder value = new StringBuilder();
    private final StringBuilder signature = new StringBuilder();
    private Block block;
    private String reason;
    private boolean done;

    AnthropicStreamAccumulator(Consumer<String> onText) {
        this.onText = onText;
    }

    @Override
    public void accept(Event event) throws IOException {
        String type = event.type();
        if (type == null) throw new IOException("Anthropic 事件缺少 type");
        if (type.startsWith("content_block_") && !Integer.valueOf(blocks.size()).equals(event.index())) {
            throw new IOException("Anthropic 内容块顺序错误");
        }
        switch (type) {
            case "content_block_start" -> startBlock(event.contentBlock());
            case "content_block_delta" -> appendDelta(event.delta());
            case "content_block_stop" -> stopBlock();
            case "message_delta" -> {
                if (event.delta() != null && event.delta().stopReason() != null) reason = event.delta().stopReason();
            }
            case "message_stop" -> {
                if (block != null) throw new IOException("内容块未结束");
                done = true;
            }
        }
    }

    /** 每次只组装一个块。保留首帧携带的文本或签名，避免与上一块串联。 */
    private void startBlock(Block initial) throws IOException {
        if (block != null || initial == null) throw new IOException("无效的内容块");
        block = initial;
        value.setLength(0);
        signature.setLength(0);
        switch (block) {
            case Text(var text) -> appendText(text);
            case Thinking(var thinking, var sig) -> {
                if (thinking != null) value.append(thinking);
                if (sig != null) signature.append(sig);
            }
            case ToolUse _, RedactedThinking _, Result _ -> {}
        }
    }

    /** 仅可见文本立即发送；工具参数、思考和签名等待内容块结束。 */
    private void appendDelta(Delta delta) throws IOException {
        if (block == null || delta == null || delta.type() == null) throw new IOException("无效的增量");
        switch (delta.type()) {
            case "text_delta" -> {
                if (!(block instanceof Text)) throw new IOException("文本增量与内容块不匹配");
                appendText(delta.text());
            }
            case "input_json_delta" -> {
                if (!(block instanceof ToolUse) || delta.partialJson() == null) throw new IOException("无效的工具参数增量");
                value.append(delta.partialJson());
            }
            case "thinking_delta" -> {
                if (!(block instanceof Thinking) || delta.thinking() == null) throw new IOException("无效的思考增量");
                value.append(delta.thinking());
            }
            case "signature_delta" -> {
                if (!(block instanceof Thinking) || delta.signature() == null) throw new IOException("无效的签名增量");
                signature.append(delta.signature());
            }
        }
    }

    private void appendText(String text) {
        if (text != null && !text.isEmpty()) {
            value.append(text);
            onText.accept(text);
        }
    }

    /** 只在参数分片完整后解析 JSON。没有增量时保留起始块的 input。 */
    private void stopBlock() throws IOException {
        if (block == null) throw new IOException("缺少 content_block_start");
        Block finished = switch (block) {
            case Text _ -> new Text(value.toString());
            case ToolUse(var id, var name, _) when !value.isEmpty() ->
                    new ToolUse(id, name, HttpLlmClient.JSON.readTree(value.toString()));
            case Thinking _ -> new Thinking(value.toString(), signature.toString());
            case ToolUse _, RedactedThinking _, Result _ -> block;
        };
        blocks.add(finished);
        block = null;
    }

    @Override
    public boolean isCompleted() {
        return done;
    }

    @Override
    public AssistantMessage finish() throws IOException {
        if (!done) throw new IOException("缺少 message_stop");
        return Response.fromStream(reason, blocks).toAssistantMessage();
    }
}
