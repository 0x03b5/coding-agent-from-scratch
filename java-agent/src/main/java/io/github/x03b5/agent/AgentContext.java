package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.CommandTool;
import java.net.URI;
import java.util.Arrays;
import java.util.List;

/**
 * 第一阶段入口：
 * - 无参数：离线演示（模拟模型调用 CommandTool，在本机真实执行，无需 API Key）
 * - --local <问题>：调用本机 Splash 服务（http://127.0.0.1:18354/v1/messages，模型 local/qwen4）
 * - <问题>：读取 ANTHROPIC_API_KEY / ANTHROPIC_MODEL / ANTHROPIC_MESSAGES_URL 单次问答
 */
public class AgentContext {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            IO.println("离线演示（Stage 1）：模型回复是模拟的，工具在本机真实执行。");
            var demo = new Agent(AgentContext::demoReply, List.of(new CommandTool()));
            demo.send("当前目录里有哪些文件？").forEach(IO::println);
            return;
        }

        boolean local = "--local".equals(args[0]);
        String question = String.join(" ", local ? Arrays.copyOfRange(args, 1, args.length) : args).trim();
        if (question.isEmpty()) {
            throw new IllegalArgumentException("请输入要提问的内容，例如：--local 当前 Java 版本是多少？");
        }

        LlmClient client = local ? splash() : configured();
        var agent = new Agent(client, List.of(new CommandTool()));
        List<Message> messages = agent.send(question);
        IO.println(((AssistantMessage) messages.getLast()).message());
    }

    static LlmClient splash() {
        return new AnthropicClient(URI.create("http://127.0.0.1:18354/v1/messages"), null, "local/qwen4");
    }

    private static LlmClient configured() {
        var env = System.getenv();
        URI url = URI.create(env.getOrDefault("ANTHROPIC_MESSAGES_URL", "https://api.anthropic.com/v1/messages"));
        return new AnthropicClient(url, required("ANTHROPIC_API_KEY"), required("ANTHROPIC_MODEL"));
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("请设置环境变量 " + name);
        }
        return value;
    }

    private static AssistantMessage demoReply(List<Message> messages, List<AgentTool> tools) {
        if (messages.getLast() instanceof ToolResults(List<ToolResult> results)) {
            return new AssistantMessage("当前目录的可见条目：" + results.getFirst().content());
        }
        var input = JsonNodeFactory.instance.objectNode().put("command", "list_files");
        return new AssistantMessage("", List.of(new ToolCall("demo-1", "command", input)));
    }
}
