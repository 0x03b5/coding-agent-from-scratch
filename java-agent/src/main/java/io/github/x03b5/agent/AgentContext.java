package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.CommandTool;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

public class AgentContext {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            IO.println("离线演示：模型回复是模拟的，工具在本机真实执行。");
            var demo = new Agent(AgentContext::demoReply, List.of(new CommandTool()));
            demo.send("当前目录里有哪些文件？").forEach(IO::println);
            return;
        }
        var options = new ArrayList<>(List.of(args));
        boolean stream = !options.remove("--no-stream");
        boolean local = options.remove("--local");
        boolean interactive = options.remove("--interactive");
        String protocol = local ? (options.isEmpty() ? "chat" : options.remove(0))
                : System.getenv().getOrDefault("AGENT_PROTOCOL", "anthropic");
        LlmClient client = local ? splash(protocol) : configured(protocol);
        var agent = new Agent(client, List.of(new CommandTool()));
        if (!options.isEmpty()) ask(agent, String.join(" ", options), stream);
        if (!interactive && !options.isEmpty()) return;

        IO.println("多轮对话（" + protocol + "），/reset 清空上下文，/exit 退出。");
        while (true) {
            String input = IO.readln("你> ");
            if (input == null || input.equals("/exit")) return;
            if (input.isBlank()) continue;
            if (input.equals("/reset")) {
                agent.reset();
                IO.println("已清空上下文。");
                continue;
            }
            try {
                ask(agent, input, stream);
            } catch (IOException | IllegalStateException e) {
                System.err.println("本轮未保存：" + e.getMessage());
            }
        }
    }

    private static void ask(Agent agent, String question, boolean stream) throws IOException, InterruptedException {
        IO.print("助手> ");
        try {
            if (stream) {
                agent.send(question, IO::print);
            } else {
                var history = agent.send(question);
                IO.print(((AssistantMessage) history.getLast()).message());
            }
        } finally {
            IO.println();
        }
    }

    // 本地模式只连回环地址，不读取或发送云服务密钥。
    static LlmClient splash(String protocol) {
        String base = "http://127.0.0.1:18354/v1/";
        String model = "local/qwen4";
        return switch (protocol) {
            case "chat" -> new OpenAiChatClient(URI.create(base + "chat/completions"), null, model);
            case "responses" -> new OpenAiResponsesClient(URI.create(base + "responses"), null, model);
            case "anthropic" -> new AnthropicClient(URI.create(base + "messages"), null, model);
            default -> throw new IllegalArgumentException("协议应为 chat、responses 或 anthropic");
        };
    }

    private static LlmClient configured(String protocol) {
        var env = System.getenv();
        if (protocol.equals("anthropic")) {
            URI url = URI.create(env.getOrDefault("ANTHROPIC_MESSAGES_URL", "https://api.anthropic.com/v1/messages"));
            return new AnthropicClient(url, required("ANTHROPIC_API_KEY"), required("ANTHROPIC_MODEL"));
        }
        String base = env.getOrDefault("OPENAI_BASE_URL", "https://api.openai.com/v1").replaceFirst("/+$", "");
        String key = required("OPENAI_API_KEY");
        String model = required("OPENAI_MODEL");
        return switch (protocol) {
            case "chat" -> new OpenAiChatClient(URI.create(base + "/chat/completions"), key, model);
            case "responses" -> new OpenAiResponsesClient(URI.create(base + "/responses"), key, model);
            default -> throw new IllegalArgumentException("协议应为 chat、responses 或 anthropic");
        };
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("请设置 " + name);
        return value;
    }

    private static AssistantMessage demoReply(List<Message> messages, List<AgentTool> tools) {
        if (messages.getLast() instanceof ToolResults(List<ToolResult> results1)) {
            return new AssistantMessage("当前目录的可见条目：" + results1.getFirst().content());
        }
        var input = JsonNodeFactory.instance.objectNode().put("command", "list_files");
        return new AssistantMessage("", List.of(new ToolCall("demo-1", "command", input)));
    }
}
