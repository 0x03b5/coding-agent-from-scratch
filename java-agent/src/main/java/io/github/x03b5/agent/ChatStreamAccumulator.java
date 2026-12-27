package io.github.x03b5.agent;

import io.github.x03b5.agent.Message.AssistantMessage;
import io.github.x03b5.agent.dto.ChatCompletions.*;
import java.io.IOException;
import java.util.TreeMap;
import java.util.function.Consumer;

/** 按工具调用的 index 拼接交错分片。finish_reason 还可能跟随用量帧，等 [DONE] 再提交。 */
final class ChatStreamAccumulator implements StreamAccumulator<Chunk> {
    private final Consumer<String> onText;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder reasoning = new StringBuilder();
    private final TreeMap<Integer, PartialCall> pending = new TreeMap<>();
    private String reason;
    private boolean done;

    ChatStreamAccumulator(Consumer<String> onText) {
        this.onText = onText;
    }

    @Override
    public void accept(Chunk event) throws IOException {
        if (event.choices() == null || event.choices().isEmpty()) return; // 仅用量帧
        var choice = event.choices().get(0);
        if (choice == null) throw new IOException("缺少候选增量");
        if (choice.finishReason() != null) reason = choice.finishReason();
        var delta = choice.delta();
        if (delta == null) return;
        if (delta.content() != null && !delta.content().isEmpty()) {
            text.append(delta.content());
            onText.accept(delta.content());
        }
        if (delta.reasoningContent() != null) reasoning.append(delta.reasoningContent());
        if (delta.toolCalls() == null) return;
        for (CallDelta fragment : delta.toolCalls()) {
            int index = fragment.index() == null ? 0 : fragment.index();
            pending.computeIfAbsent(index, key -> new PartialCall()).append(fragment);
        }
    }

    @Override
    public void onDone() {
        done = true;
    }

    @Override
    public boolean isCompleted() {
        return done;
    }

    @Override
    public AssistantMessage finish() throws IOException {
        if (!done) throw new IOException("Chat 未收到 [DONE]");
        var calls = pending.values().stream().map(PartialCall::toCall).toList();
        return Choice.fromStream(text.toString(), calls, reasoning.toString(), reason).toAssistantMessage();
    }

    /** 分片共享一个调用 ID，函数名和参数可能分多次到达。 */
    private static final class PartialCall {
        private String id;
        private final StringBuilder name = new StringBuilder();
        private final StringBuilder arguments = new StringBuilder();

        void append(CallDelta fragment) {
            if (fragment.id() != null) id = fragment.id();
            var function = fragment.function();
            if (function == null) return;
            if (function.name() != null) name.append(function.name());
            if (function.arguments() != null) arguments.append(function.arguments());
        }

        Call toCall() {
            return new Call(id, "function", new FunctionCall(name.toString(), arguments.toString()));
        }
    }
}
