package io.github.x03b5.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.x03b5.agent.dto.ToolSchema;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * 在工作目录内通过 {@code /bin/sh -c} 执行 Shell 命令，支持超时强杀与 8KB 输出截断。
 */
public final class ShellTool implements AgentTool {
    static final int DEFAULT_TIMEOUT_SECONDS = 15;
    static final int MAX_TIMEOUT_SECONDS = 60;
    static final int MAX_OUTPUT_BYTES = 8 * 1024;
    private final Workspace workspace;

    public ShellTool(Workspace workspace) {
        this.workspace = Objects.requireNonNull(workspace, "workspace 不能为空");
    }

    @Override
    public String name() {
        return "shell";
    }

    @Override
    public String description() {
        return "在工作目录内通过 /bin/sh -c 执行 Shell 命令（默认超时 15 秒，最大 60 秒，合并捕获 stdout 与 stderr 并截断至 8KB）。需要用户审批。";
    }

    @Override
    public ToolRisk risk() {
        return ToolRisk.EXEC;
    }

    @Override
    public String approvalSummary(JsonNode input) {
        String command = input != null && input.path("command").isTextual() ? input.path("command").asText() : "<未提供>";
        int timeout = DEFAULT_TIMEOUT_SECONDS;
        if (input != null && input.has("timeout_seconds") && input.get("timeout_seconds").isIntegralNumber()) {
            timeout = Math.clamp(input.get("timeout_seconds").asInt(), 1, MAX_TIMEOUT_SECONDS);
        }
        return "执行命令：" + command + "（超时 " + timeout + "s，目录 " + workspace.root() + "）";
    }

    @Override
    public ToolSchema inputSchema() {
        Map<String, ToolSchema.Property> props = new LinkedHashMap<>();
        props.put("command", new ToolSchema.Property("string", "要执行的 Shell 命令"));
        props.put("timeout_seconds", new ToolSchema.Property("integer", "超时时间（秒），默认 15，最大 60"));
        return new ToolSchema("object", props, List.of("command"), false);
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        if (input == null || !input.isObject() || !input.path("command").isTextual() || input.path("command").asText().isBlank()) {
            throw new IllegalArgumentException("需要非空字符串参数 command");
        }
        String command = input.get("command").asText();
        int timeoutSeconds = parseTimeout(input);

        Process process = new ProcessBuilder("/bin/sh", "-c", command)
                .directory(workspace.root().toFile())
                .redirectErrorStream(true)
                .start();

        var captured = new ByteArrayOutputStream();
        boolean[] truncated = {false};
        // 单独线程持续排空管道，避免输出超过操作系统缓冲区时与 waitFor 发生死锁。
        Thread reader = Thread.ofVirtual().start(() -> {
            byte[] buf = new byte[4096];
            try (InputStream in = process.getInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    int remaining = (MAX_OUTPUT_BYTES + 1) - captured.size();
                    if (remaining > 0) {
                        int toWrite = Math.min(n, remaining);
                        captured.write(buf, 0, toWrite);
                    }
                    if (captured.size() > MAX_OUTPUT_BYTES) {
                        truncated[0] = true;
                    }
                }
            } catch (IOException ignored) {
                // 进程被强制终止时管道关闭属预期行为。
            }
        });

        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            reader.join(1000);
        } catch (InterruptedException e) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("命令执行被中断");
        }

        byte[] raw = captured.toByteArray();
        String output = ReadFileTool.truncateUtf8(raw, MAX_OUTPUT_BYTES);
        String body = output.isEmpty() ? "(无输出)" : output;
        if (truncated[0]) {
            body += "\n...（输出已截断，仅保留前 8KB）";
        }
        if (!finished) {
            return "exit_code: -1 (命令超时，超过 " + timeoutSeconds + " 秒已强制终止)\n" + body;
        }
        return "exit_code: " + process.exitValue() + "\n" + body;
    }

    private static int parseTimeout(JsonNode input) {
        if (!input.has("timeout_seconds") || input.get("timeout_seconds").isNull()) {
            return DEFAULT_TIMEOUT_SECONDS;
        }
        JsonNode node = input.get("timeout_seconds");
        if (!node.isIntegralNumber() || node.asInt() < 1) {
            throw new IllegalArgumentException("timeout_seconds 必须是大于等于 1 的整数");
        }
        return Math.min(node.asInt(), MAX_TIMEOUT_SECONDS);
    }
}
