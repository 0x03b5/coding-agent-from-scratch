package io.github.x03b5.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 基于 stdio 换行分隔 JSON-RPC 2.0 的最小 MCP 客户端。
 *
 * <p>生命周期：启动子进程 → {@code initialize} 握手 → {@code notifications/initialized} →
 * {@code tools/list} 发现工具 → {@code tools/call} 调用工具 → {@link #close()} 清理子进程。
 */
public final class McpStdioClient implements AutoCloseable {
    public static final String PROTOCOL_VERSION = "2024-11-05";
    public static final String CLIENT_NAME = "java-agent";
    public static final String CLIENT_VERSION = "0.6.0";
    private static final int MAX_STDERR_BYTES = 4096;
    private static final int MAX_LIST_PAGES = 20;
    private static final ObjectMapper JSON = new ObjectMapper();

    public record CallResult(String text, boolean isError) {
        public CallResult {
            text = text == null ? "" : text;
        }
    }

    private final McpServerConfig config;
    private final Process process;
    private final OutputStream stdin;
    private final Object writeLock = new Object();
    private final AtomicLong nextId = new AtomicLong(1);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentHashMap<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final ByteArrayOutputStream stderrBuffer = new ByteArrayOutputStream();
    private final Object stderrLock = new Object();

    private volatile String serverName = "";
    private volatile String serverVersion = "";

    private McpStdioClient(McpServerConfig config, Process process) {
        this.config = config;
        this.process = process;
        this.stdin = process.getOutputStream();

        Thread.ofVirtual()
                .name("mcp-stderr-" + config.name())
                .start(() -> drainStderr(process.getErrorStream()));
        Thread.ofVirtual()
                .name("mcp-stdout-" + config.name())
                .start(() -> readStdoutLoop(process.getInputStream()));
    }

    /** 启动 MCP 子进程并完成 {@code initialize} + {@code notifications/initialized} 握手。 */
    public static McpStdioClient connect(McpServerConfig config, Path workspaceRoot) throws IOException {
        Objects.requireNonNull(config, "config 不能为空");
        Objects.requireNonNull(workspaceRoot, "workspaceRoot 不能为空");

        List<String> command = new ArrayList<>();
        command.add(config.command());
        command.addAll(config.args());

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workspaceRoot.toAbsolutePath().normalize().toFile());
        if (!config.env().isEmpty()) {
            pb.environment().putAll(config.env());
        }

        Process process = pb.start();
        McpStdioClient client = new McpStdioClient(config, process);
        try {
            client.initialize();
            return client;
        } catch (IOException | RuntimeException e) {
            client.close();
            throw e;
        }
    }

    private void initialize() throws IOException {
        ObjectNode clientInfo = JSON.createObjectNode();
        clientInfo.put("name", CLIENT_NAME);
        clientInfo.put("version", CLIENT_VERSION);

        ObjectNode params = JSON.createObjectNode();
        params.put("protocolVersion", PROTOCOL_VERSION);
        params.set("capabilities", JSON.createObjectNode());
        params.set("clientInfo", clientInfo);

        JsonNode result = sendRequest("initialize", params, config.timeoutSeconds());
        JsonNode serverInfo = result.path("serverInfo");
        this.serverName = serverInfo.path("name").asText(config.name());
        this.serverVersion = serverInfo.path("version").asText("");

        sendNotification("notifications/initialized", JSON.createObjectNode());
    }

    /** 调用 {@code tools/list} 发现远端 MCP Server 暴露的全部工具。 */
    public List<McpToolInfo> listTools() throws IOException {
        List<McpToolInfo> tools = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_LIST_PAGES; page++) {
            ObjectNode params = JSON.createObjectNode();
            if (cursor != null && !cursor.isBlank()) {
                params.put("cursor", cursor);
            }
            JsonNode result = sendRequest("tools/list", params, config.timeoutSeconds());
            JsonNode toolsArray = result.path("tools");
            if (toolsArray.isArray()) {
                for (JsonNode item : toolsArray) {
                    if (!item.isObject()) {
                        continue;
                    }
                    String name = item.path("name").asText("");
                    if (name.isBlank()) {
                        continue;
                    }
                    String description = item.path("description").asText("");
                    JsonNode inputSchema = item.get("inputSchema");
                    boolean readOnlyHint = item.path("annotations").path("readOnlyHint").asBoolean(
                            item.path("readOnlyHint").asBoolean(false));
                    tools.add(new McpToolInfo(name, description, inputSchema, readOnlyHint));
                }
            }
            String nextCursor = result.path("nextCursor").asText("");
            if (nextCursor.isBlank()) {
                break;
            }
            cursor = nextCursor;
        }
        return List.copyOf(tools);
    }

    /** 调用 {@code tools/call} 执行远端 MCP 工具并解析文本内容与 {@code isError} 标记。 */
    public CallResult callTool(String toolName, JsonNode arguments) throws IOException {
        if (toolName == null || toolName.isBlank()) {
            throw new IllegalArgumentException("toolName 不能为空");
        }
        ObjectNode params = JSON.createObjectNode();
        params.put("name", toolName);
        params.set("arguments", (arguments != null && arguments.isObject()) ? arguments : JSON.createObjectNode());

        JsonNode result = sendRequest("tools/call", params, config.timeoutSeconds());
        boolean isError = result.path("isError").asBoolean(false);
        String text = extractContentText(result.get("content"));
        return new CallResult(text, isError);
    }

    public McpServerConfig config() {
        return config;
    }

    public String serverName() {
        return serverName;
    }

    public String serverVersion() {
        return serverVersion;
    }

    public boolean isAlive() {
        return !closed.get() && process.isAlive();
    }

    private JsonNode sendRequest(String method, ObjectNode params, int timeoutSeconds) throws IOException {
        if (closed.get()) {
            throw new IOException("MCP 客户端已关闭：" + config.name());
        }
        long id = nextId.getAndIncrement();
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        if (params != null) {
            request.set("params", params);
        }

        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            writeLine(JSON.writeValueAsString(request));
        } catch (IOException e) {
            pending.remove(id);
            throw e;
        }

        try {
            JsonNode response = future.get(timeoutSeconds, TimeUnit.SECONDS);
            JsonNode error = response.get("error");
            if (error != null && !error.isNull()) {
                int code = error.path("code").asInt(-1);
                String message = error.path("message").asText(error.toString());
                throw new IOException("MCP[" + config.name() + "] " + method + " 返回错误(" + code + ")：" + message);
            }
            JsonNode result = response.get("result");
            return result == null ? JSON.createObjectNode() : result;
        } catch (TimeoutException e) {
            pending.remove(id);
            throw new IOException("MCP[" + config.name() + "] 调用 " + method + " 超时（" + timeoutSeconds + "s）", e);
        } catch (InterruptedException e) {
            pending.remove(id);
            Thread.currentThread().interrupt();
            throw new IOException("MCP[" + config.name() + "] 调用 " + method + " 被中断", e);
        } catch (ExecutionException e) {
            pending.remove(id);
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioe) {
                throw ioe;
            }
            throw new IOException("MCP[" + config.name() + "] 调用 " + method + " 失败："
                    + (cause == null ? e.getMessage() : cause.getMessage()), cause);
        }
    }

    private void sendNotification(String method, ObjectNode params) throws IOException {
        if (closed.get()) {
            throw new IOException("MCP 客户端已关闭：" + config.name());
        }
        ObjectNode notification = JSON.createObjectNode();
        notification.put("jsonrpc", "2.0");
        notification.put("method", method);
        if (params != null) {
            notification.set("params", params);
        }
        writeLine(JSON.writeValueAsString(notification));
    }

    private void writeLine(String jsonLine) throws IOException {
        byte[] bytes = (jsonLine + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (writeLock) {
            stdin.write(bytes);
            stdin.flush();
        }
    }

    private void readStdoutLoop(InputStream stdout) {
        try (var reader = new BufferedReader(new InputStreamReader(stdout, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
                    continue;
                }
                JsonNode msg;
                try {
                    msg = JSON.readTree(trimmed);
                } catch (IOException ignored) {
                    // 忽略子进程向 stdout 打印的非 JSON 杂讯。
                    continue;
                }
                if (msg == null || !msg.isObject()) {
                    continue;
                }
                JsonNode idNode = msg.get("id");
                if (idNode == null || idNode.isNull()) {
                    // 无 id 的消息为服务端通知，安全忽略。
                    continue;
                }
                Long id = parseId(idNode);
                if (id == null) {
                    continue;
                }
                CompletableFuture<JsonNode> waiter = pending.remove(id);
                if (waiter != null) {
                    waiter.complete(msg);
                }
            }
        } catch (IOException ignored) {
            // 进程关闭或管道断开时退出读取循环。
        } finally {
            String stderrTail = recentStderr();
            String reason = "MCP[" + config.name() + "] 进程连接已断开"
                    + (stderrTail.isBlank() ? "" : "（stderr: " + stderrTail + "）");
            failAllPending(new IOException(reason));
        }
    }

    private static Long parseId(JsonNode idNode) {
        if (idNode.isIntegralNumber()) {
            return idNode.asLong();
        }
        if (idNode.isTextual()) {
            try {
                return Long.parseLong(idNode.asText().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private void drainStderr(InputStream stderr) {
        byte[] buf = new byte[1024];
        try (stderr) {
            int n;
            while ((n = stderr.read(buf)) != -1) {
                synchronized (stderrLock) {
                    int remaining = MAX_STDERR_BYTES - stderrBuffer.size();
                    if (remaining > 0) {
                        stderrBuffer.write(buf, 0, Math.min(n, remaining));
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private String recentStderr() {
        synchronized (stderrLock) {
            return stderrBuffer.toString(StandardCharsets.UTF_8).trim();
        }
    }

    private void failAllPending(IOException error) {
        for (var entry : pending.entrySet()) {
            CompletableFuture<JsonNode> future = pending.remove(entry.getKey());
            if (future != null) {
                future.completeExceptionally(error);
            }
        }
    }

    private static String extractContentText(JsonNode contentNode) {
        if (contentNode == null || contentNode.isNull()) {
            return "";
        }
        if (contentNode.isTextual()) {
            return contentNode.asText();
        }
        if (!contentNode.isArray()) {
            return contentNode.toString();
        }
        List<String> parts = new ArrayList<>();
        for (JsonNode item : contentNode) {
            if (item == null || item.isNull()) {
                continue;
            }
            if (item.isObject()) {
                String type = item.path("type").asText("");
                if ("text".equals(type) || item.has("text")) {
                    parts.add(item.path("text").asText(""));
                } else {
                    parts.add(item.toString());
                }
            } else {
                parts.add(item.asText());
            }
        }
        return String.join("\n", parts);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            synchronized (writeLock) {
                stdin.close();
            }
        } catch (IOException ignored) {
        }
        try {
            if (!process.waitFor(300, TimeUnit.MILLISECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        } finally {
            failAllPending(new IOException("MCP[" + config.name() + "] 客户端已关闭"));
        }
    }
}
