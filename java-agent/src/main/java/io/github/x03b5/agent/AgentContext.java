package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.github.x03b5.agent.Message.*;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.DefaultTools;
import io.github.x03b5.agent.tools.Workspace;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public class AgentContext {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            runOfflineDemo();
            return;
        }
        boolean stream = true;
        boolean local = false;
        boolean interactive = false;
        boolean autoApprove = false;
        Path workspacePath = Path.of(".");
        var positional = new ArrayList<String>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--no-stream" -> stream = false;
                case "--local" -> local = true;
                case "--interactive" -> interactive = true;
                case "--auto-approve" -> autoApprove = true;
                case "--workspace" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("缺少 --workspace 目录参数");
                    }
                    workspacePath = Path.of(args[++i]);
                }
                default -> {
                    if (arg.startsWith("--workspace=")) {
                        String dir = arg.substring("--workspace=".length());
                        if (dir.isBlank()) {
                            throw new IllegalArgumentException("缺少 --workspace 目录参数");
                        }
                        workspacePath = Path.of(dir);
                    } else {
                        positional.add(arg);
                    }
                }
            }
        }

        String protocol = local ? (positional.isEmpty() ? "chat" : positional.removeFirst())
                : System.getenv().getOrDefault("AGENT_PROTOCOL", "anthropic");
        Workspace workspace = new Workspace(workspacePath);
        List<AgentTool> tools = DefaultTools.create(workspace);
        ToolApprover approver = autoApprove ? ToolApprover.ALLOW_ALL : interactiveApprover();
        LlmClient client = local ? splash(protocol) : configured(protocol);
        var agent = new Agent(client, tools, approver);

        if (!positional.isEmpty()) {
            ask(agent, String.join(" ", positional), stream);
        }
        if (!interactive && !positional.isEmpty()) {
            return;
        }

        IO.println("工作目录：" + workspace.root());
        if (autoApprove) {
            IO.println("注意：已启用 --auto-approve，写入与 Shell 工具将自动放行。");
        }
        IO.println("多轮对话（" + protocol + "），/reset 清空上下文与会话授权，/exit 退出。");
        while (true) {
            String input = IO.readln("你> ");
            if (input == null || input.equals("/exit")) return;
            if (input.isBlank()) continue;
            if (input.equals("/reset")) {
                agent.reset();
                IO.println("已清空上下文与本会话已记住的工具授权。");
                continue;
            }
            try {
                ask(agent, input, stream);
            } catch (IOException | IllegalStateException e) {
                System.err.println("本轮未保存：" + e.getMessage());
            }
        }
    }

    static ToolApprover interactiveApprover() {
        return request -> {
            IO.println();
            IO.println("需要审批工具调用：[" + request.risk() + "] " + request.toolName());
            IO.println("操作摘要：" + request.summary());
            String answer = IO.readln("[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n): ");
            return parseApprovalDecision(answer);
        };
    }

    static ApprovalDecision parseApprovalDecision(String answer) {
        if (answer == null) {
            return ApprovalDecision.DENY;
        }
        return switch (answer.trim().toLowerCase(Locale.ROOT)) {
            case "y", "yes" -> ApprovalDecision.ALLOW_ONCE;
            case "a", "always" -> ApprovalDecision.ALLOW_SESSION;
            default -> ApprovalDecision.DENY;
        };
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

    /**
     * 第三阶段离线演示：在临时工作目录中演示只读工具自动放行、write_file 审批通过、edit_file 审批拒绝后的优雅恢复。
     */
    private static void runOfflineDemo() throws IOException, InterruptedException {
        Path tempDir = Files.createTempDirectory("java-agent-stage3-demo-");
        try {
            Files.writeString(tempDir.resolve("README.txt"),
                    "Hello from Stage 3 demo!\nWorkspace sandbox protects files.\n", StandardCharsets.UTF_8);
            Workspace workspace = new Workspace(tempDir);
            List<AgentTool> tools = DefaultTools.create(workspace);

            IO.println("离线演示（Stage 3）：模型回复为脚本模拟，工具在临时目录真实执行，无需 API Key。");
            IO.println("临时工作目录：" + workspace.root());

            ToolApprover demoApprover = request -> {
                ApprovalDecision decision = switch (request.toolName()) {
                    case "write_file" -> ApprovalDecision.ALLOW_ONCE;
                    default -> ApprovalDecision.DENY;
                };
                IO.println("[审批演示] [" + request.risk() + "] " + request.toolName()
                        + " -> " + request.summary() + " => " + decision);
                return decision;
            };

            var demo = new Agent(AgentContext::demoReply, tools, demoApprover);
            List<Message> history = demo.send("检查当前工作目录，创建 notes.txt，并尝试修改 README.txt。");
            for (Message message : history) {
                if (message instanceof SystemMessage) continue;
                IO.println(message);
            }
            IO.println("验证 README.txt 未被修改：" + Files.readString(workspace.root().resolve("README.txt")).trim());
            IO.println("验证 notes.txt 已写入：" + Files.readString(workspace.root().resolve("notes.txt")).trim());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static AssistantMessage demoReply(List<Message> messages, List<AgentTool> tools) {
        long toolTurns = messages.stream().filter(m -> m instanceof ToolResults).count();
        return switch ((int) toolTurns) {
            case 0 -> new AssistantMessage("先查看目录并读取 README.txt（只读工具自动执行）。", List.of(
                    new ToolCall("demo-1", "list_files", JsonNodeFactory.instance.objectNode()),
                    new ToolCall("demo-2", "read_file", JsonNodeFactory.instance.objectNode().put("path", "README.txt"))
            ));
            case 1 -> new AssistantMessage("接下来写入 notes.txt（需要审批）。", List.of(
                    new ToolCall("demo-3", "write_file", JsonNodeFactory.instance.objectNode()
                            .put("path", "notes.txt")
                            .put("content", "Stage 3 demo note\n"))
            ));
            case 2 -> new AssistantMessage("现在尝试修改 README.txt（演示用户拒绝审批）。", List.of(
                    new ToolCall("demo-4", "edit_file", JsonNodeFactory.instance.objectNode()
                            .put("path", "README.txt")
                            .put("old_text", "Hello")
                            .put("new_text", "Hi"))
            ));
            default -> {
                ToolResults last = (ToolResults) messages.getLast();
                String deniedReason = last.results().getFirst().content();
                yield new AssistantMessage("演示完成：已自动执行只读工具 list_files/read_file，已获批创建 notes.txt；"
                        + "由于「" + deniedReason + "」，已保留 README.txt 原样不变。");
            }
        };
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        }
    }
}
