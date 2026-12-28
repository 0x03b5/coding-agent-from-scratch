package io.github.x03b5.agent.acp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.ApprovalDecision;
import io.github.x03b5.agent.ApprovalRequest;
import io.github.x03b5.agent.MaxStepsExceededException;
import io.github.x03b5.agent.Message;
import io.github.x03b5.agent.SessionRecord;
import io.github.x03b5.agent.SessionStore;
import io.github.x03b5.agent.SessionSummary;
import io.github.x03b5.agent.ToolApprover;
import io.github.x03b5.agent.TurnCancelledException;
import io.github.x03b5.agent.events.AgentEvent;
import io.github.x03b5.agent.events.EventBus;
import io.github.x03b5.agent.mcp.McpServerConfig;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 标准 ACP (Agent Client Protocol) v1 双向 stdio JSON-RPC 2.0 服务端。
 *
 * <p>核心并发模型：
 * <ul>
 *   <li>主读取循环在调用线程上按行读取换行分隔（NDJSON）的 JSON-RPC 2.0 帧；</li>
 *   <li>{@code session/prompt} 派发到 Java 25 虚拟线程异步执行，主读取循环保持畅通，
 *       以便实时接收客户端返回的 {@code session/request_permission} 响应与 {@code session/cancel} 取消通知；</li>
 *   <li>所有写向 {@code out} 的帧均严格同步并以单行紧凑 JSON + {@code \n} + {@code flush()} 输出，
 *       任何诊断日志仅输出到 {@code logErr}（默认 {@code System.err}），绝不污染 stdio 协议流。</li>
 * </ul>
 */
public final class AcpServer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectNode CANCELLED_PERMISSION_SENTINEL = buildCancelledPermissionSentinel();

    private final BufferedReader in;
    private final PrintWriter out;
    private final AcpServerConfig config;
    private final AcpSessionFactory sessionFactory;

    private final AtomicLong nextOutgoingId = new AtomicLong(0);
    private final ConcurrentHashMap<String, CompletableFuture<JsonNode>> pendingResponses = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ManagedSession> activeSessions = new ConcurrentHashMap<>();
    private final ExecutorService promptExecutor = Executors.newVirtualThreadPerTaskExecutor();
    // 单一常驻写线程：保证所有输出帧严格 FIFO 串行落盘，同时兼容内存 PipedInputStream/PipedOutputStream 测试。
    private final ExecutorService writerExecutor = Executors.newSingleThreadExecutor(
            r -> Thread.ofVirtual().name("acp-writer").unstarted(r));

    public AcpServer(
            InputStream in,
            OutputStream out,
            AcpServerConfig config,
            AcpSessionFactory sessionFactory) {
        this(
                new BufferedReader(new InputStreamReader(Objects.requireNonNull(in, "in 不能为空"), StandardCharsets.UTF_8)),
                new PrintWriter(new OutputStreamWriter(Objects.requireNonNull(out, "out 不能为空"), StandardCharsets.UTF_8), false),
                config,
                sessionFactory);
    }

    public AcpServer(
            BufferedReader in,
            PrintWriter out,
            AcpServerConfig config,
            AcpSessionFactory sessionFactory) {
        this.in = Objects.requireNonNull(in, "in 不能为空");
        this.out = Objects.requireNonNull(out, "out 不能为空");
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.sessionFactory = Objects.requireNonNull(sessionFactory, "sessionFactory 不能为空");
    }

    /** 阻塞运行主读取循环，直到输入流 EOF 或发生不可恢复的读取异常，退出时自动清理所有活跃会话与子进程。 */
    public void run() {
        try {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                handleRawLine(line);
            }
        } catch (IOException e) {
            logErr("读取输入流结束或异常：" + e.getMessage());
        } finally {
            shutdown();
        }
    }

    private void handleRawLine(String line) {
        JsonNode msg;
        try {
            msg = JSON.readTree(line);
        } catch (JsonProcessingException e) {
            sendError(null, AcpProtocol.ERR_PARSE, "Parse error: " + e.getOriginalMessage());
            return;
        }
        if (msg == null || !msg.isObject()) {
            sendError(null, AcpProtocol.ERR_INVALID_REQUEST, "Invalid Request: expected JSON object");
            return;
        }

        boolean hasMethod = msg.has("method") && msg.get("method").isTextual();
        boolean hasId = msg.has("id") && !msg.get("id").isNull();

        // 1. 双向 JSON-RPC：匹配客户端对 Agent 主动发起请求（如 session/request_permission）的响应
        if (!hasMethod && hasId && (msg.has("result") || msg.has("error"))) {
            String key = AcpProtocol.idKey(msg.get("id"));
            CompletableFuture<JsonNode> pending = pendingResponses.remove(key);
            if (pending != null) {
                pending.complete(msg);
            }
            return;
        }

        if (!hasMethod) {
            if (hasId) {
                sendError(msg.get("id"), AcpProtocol.ERR_INVALID_REQUEST, "Invalid Request: missing method");
            }
            return;
        }

        String method = msg.get("method").asText();
        JsonNode id = hasId ? msg.get("id") : null;
        JsonNode params = msg.has("params") && msg.get("params").isObject()
                ? msg.get("params")
                : JSON.createObjectNode();

        switch (method) {
            case "initialize" -> handleInitialize(id);
            case "session/new" -> handleSessionNew(id, params);
            case "session/list" -> handleSessionList(id, params);
            case "session/load" -> handleSessionLoad(id, params);
            case "session/prompt" -> handleSessionPrompt(id, params);
            case "session/cancel" -> handleSessionCancel(id, params);
            case "session/close" -> handleSessionClose(id, params);
            default -> {
                if (id != null) {
                    sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "Method not found: " + method);
                }
            }
        }
    }

    private void handleInitialize(JsonNode id) {
        if (id != null) {
            sendResult(id, AcpProtocol.buildInitializeResult(JSON));
        }
    }

    private void handleSessionNew(JsonNode id, JsonNode params) {
        try {
            Path cwd = resolveWorkspaceDir(params.path("cwd").asText(null));
            List<McpServerConfig> clientMcp = AcpProtocol.parseMcpServers(params.get("mcpServers"));
            SessionStore sessionStore = resolveSessionStore(cwd);
            String sessionId = SessionStore.generateSessionId();

            ManagedSession managed = createManagedSession(sessionId, cwd, clientMcp, sessionStore);
            // 立即保存初始会话记录，便于客户端随时通过 session/list 与 session/load 发现和恢复
            managed.runtime().agent().saveSession();
            activeSessions.put(sessionId, managed);

            if (id != null) {
                ObjectNode result = JSON.createObjectNode();
                result.put("sessionId", sessionId);
                sendResult(id, result);
            }
        } catch (IllegalArgumentException e) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INVALID_PARAMS, "Invalid params: " + e.getMessage());
        } catch (IOException | RuntimeException e) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INTERNAL, "Failed to create session: " + safeMessage(e));
        }
    }

    private void handleSessionList(JsonNode id, JsonNode params) {
        try {
            String rawCwd = params.path("cwd").asText(null);
            Path targetWorkspace = resolveWorkspaceDir(rawCwd);
            SessionStore sessionStore = resolveSessionStore(targetWorkspace);

            Map<String, SessionListItem> merged = new LinkedHashMap<>();

            // 1. 从磁盘持久化仓库加载已有会话
            List<SessionSummary> storedList = sessionStore.list();
            for (SessionSummary summary : storedList) {
                String title = "";
                try {
                    Optional<SessionRecord> rec = sessionStore.load(summary.sessionId());
                    if (rec.isPresent()) {
                        title = AcpProtocol.deriveTitle(rec.get().messages());
                    }
                } catch (IOException | IllegalArgumentException ignored) {
                }
                merged.put(summary.sessionId(), new SessionListItem(
                        summary.sessionId(),
                        targetWorkspace.toString(),
                        title,
                        summary.updatedAt()));
            }

            // 2. 合并当前内存中的活跃会话（保留其真实 cwd 与最新消息标题）
            for (ManagedSession active : activeSessions.values()) {
                if (rawCwd != null && !rawCwd.isBlank() && !active.cwd().equals(targetWorkspace)) {
                    continue;
                }
                SessionRecord snapshot = active.runtime().agent().toSessionRecord();
                String title = AcpProtocol.deriveTitle(snapshot.messages());
                SessionListItem existing = merged.get(active.sessionId());
                String updatedAt = existing != null && !existing.updatedAt().isBlank()
                        ? existing.updatedAt()
                        : snapshot.updatedAt();
                merged.put(active.sessionId(), new SessionListItem(
                        active.sessionId(),
                        active.cwd().toString(),
                        title.isEmpty() && existing != null ? existing.title() : title,
                        updatedAt));
            }

            List<SessionListItem> sorted = new ArrayList<>(merged.values());
            sorted.sort(Comparator.comparing(SessionListItem::updatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(SessionListItem::sessionId, Comparator.reverseOrder()));

            ArrayNode sessionsNode = JSON.createArrayNode();
            for (SessionListItem item : sorted) {
                ObjectNode entry = JSON.createObjectNode();
                entry.put("sessionId", item.sessionId());
                entry.put("cwd", item.cwd());
                entry.put("title", item.title());
                entry.put("updatedAt", item.updatedAt());
                sessionsNode.add(entry);
            }

            if (id != null) {
                ObjectNode result = JSON.createObjectNode();
                result.set("sessions", sessionsNode);
                sendResult(id, result);
            }
        } catch (IllegalArgumentException e) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INVALID_PARAMS, "Invalid params: " + e.getMessage());
        } catch (IOException | RuntimeException e) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INTERNAL, "Failed to list sessions: " + safeMessage(e));
        }
    }

    private void handleSessionLoad(JsonNode id, JsonNode params) {
        try {
            String rawSessionId = params.path("sessionId").asText("");
            String sessionId = SessionStore.validateSessionId(rawSessionId);
            Path cwd = resolveWorkspaceDir(params.path("cwd").asText(null));
            List<McpServerConfig> clientMcp = AcpProtocol.parseMcpServers(params.get("mcpServers"));
            SessionStore sessionStore = resolveSessionStore(cwd);

            Optional<SessionRecord> loaded = sessionStore.load(sessionId);
            if (loaded.isEmpty()) {
                ManagedSession existing = activeSessions.get(sessionId);
                if (existing != null) {
                    loaded = Optional.of(existing.runtime().agent().toSessionRecord());
                }
            }
            if (loaded.isEmpty()) {
                sendErrorIfRequest(id, AcpProtocol.ERR_INVALID_PARAMS, "Session not found: " + sessionId);
                return;
            }

            SessionRecord record = loaded.get();
            ManagedSession replacement = createManagedSession(sessionId, cwd, clientMcp, sessionStore);
            replacement.runtime().agent().restore(record);

            ManagedSession previous = activeSessions.put(sessionId, replacement);
            if (previous != null) {
                previous.cancelActiveTurn();
                previous.close();
            }

            // 按 ACP 规范：在返回 session/load 响应前，通过 session/update 回放历史文本轮次
            replaySessionHistory(sessionId, record.messages());

            if (id != null) {
                ObjectNode result = JSON.createObjectNode();
                result.put("sessionId", sessionId);
                sendResult(id, result);
            }
        } catch (IllegalArgumentException e) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INVALID_PARAMS, "Invalid params: " + e.getMessage());
        } catch (IOException | RuntimeException e) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INTERNAL, "Failed to load session: " + safeMessage(e));
        }
    }

    private void handleSessionPrompt(JsonNode id, JsonNode params) {
        String sessionId = params.path("sessionId").asText("");
        if (sessionId.isBlank()) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INVALID_PARAMS, "Invalid params: sessionId is required");
            return;
        }
        ManagedSession session = activeSessions.get(sessionId);
        if (session == null) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INVALID_PARAMS, "Session not found: " + sessionId);
            return;
        }
        String promptText = AcpProtocol.extractPromptText(params.get("prompt"));
        if (promptText.isBlank()) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INVALID_PARAMS, "Invalid params: prompt content is empty");
            return;
        }

        // 在主读取线程上预先占槽，确保紧随其后的 session/cancel 通知绝不会错过该轮次
        ActiveTurn turn = new ActiveTurn();
        if (!session.tryBeginTurn(turn)) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INVALID_PARAMS, "Session already has an active prompt: " + sessionId);
            return;
        }

        promptExecutor.submit(() -> executePromptTurn(id, session, turn, promptText));
    }

    private void executePromptTurn(JsonNode requestId, ManagedSession session, ActiveTurn turn, String promptText) {
        String sessionId = session.sessionId();
        turn.attachThread(Thread.currentThread());
        EventBus.Subscription subscription = null;
        try {
            if (turn.isCancelled()) {
                sendStopReason(requestId, AcpProtocol.STOP_CANCELLED);
                return;
            }

            subscription = session.runtime().agent().eventBus().subscribe(event -> {
                if (!sessionId.equals(event.sessionId())) {
                    return;
                }
                if (AgentEvent.TOOL_BEFORE.equals(event.type())) {
                    sendToolCallUpdateBefore(sessionId, event);
                } else if (AgentEvent.TOOL_AFTER.equals(event.type())) {
                    sendToolCallUpdateAfter(sessionId, event);
                }
            });

            session.runtime().agent().send(
                    promptText,
                    delta -> {
                        if (delta != null && !delta.isEmpty()) {
                            sendMessageChunk(sessionId, "agent_message_chunk", delta);
                        }
                    },
                    turn::isCancelled);

            sendStopReason(requestId, AcpProtocol.STOP_END_TURN);
        } catch (TurnCancelledException e) {
            sendStopReason(requestId, AcpProtocol.STOP_CANCELLED);
        } catch (InterruptedException e) {
            if (turn.isCancelled()) {
                sendStopReason(requestId, AcpProtocol.STOP_CANCELLED);
            } else {
                sendErrorIfRequest(requestId, AcpProtocol.ERR_INTERNAL, "Prompt interrupted: " + safeMessage(e));
            }
        } catch (MaxStepsExceededException e) {
            sendStopReason(requestId, AcpProtocol.STOP_MAX_TURN_REQUESTS);
        } catch (IOException | RuntimeException e) {
            if (turn.isCancelled()) {
                sendStopReason(requestId, AcpProtocol.STOP_CANCELLED);
            } else {
                sendErrorIfRequest(requestId, AcpProtocol.ERR_INTERNAL, "Prompt failed: " + safeMessage(e));
            }
        } finally {
            if (subscription != null) {
                subscription.close();
            }
            session.clearActiveTurn(turn);
            // 清除虚拟线程上的中断标记，避免影响后续复用或清理逻辑
            Thread.interrupted();
        }
    }

    private void handleSessionCancel(JsonNode id, JsonNode params) {
        String sessionId = params.path("sessionId").asText("");
        if (!sessionId.isBlank()) {
            ManagedSession session = activeSessions.get(sessionId);
            if (session != null) {
                session.cancelActiveTurn();
            }
        }
        if (id != null) {
            sendResult(id, JSON.createObjectNode());
        }
    }

    private void handleSessionClose(JsonNode id, JsonNode params) {
        String sessionId = params.path("sessionId").asText("");
        if (sessionId.isBlank()) {
            sendErrorIfRequest(id, AcpProtocol.ERR_INVALID_PARAMS, "Invalid params: sessionId is required");
            return;
        }
        ManagedSession removed = activeSessions.remove(sessionId);
        if (removed != null) {
            removed.cancelActiveTurn();
            removed.close();
        }
        if (id != null) {
            sendResult(id, JSON.createObjectNode());
        }
    }

    private ManagedSession createManagedSession(
            String sessionId, Path cwd, List<McpServerConfig> clientMcp, SessionStore sessionStore)
            throws IOException {
        AtomicReference<ManagedSession> sessionRef = new AtomicReference<>();
        ToolApprover approver = config.autoApprove()
                ? ToolApprover.ALLOW_ALL
                : request -> requestClientPermission(sessionRef.get(), request);
        AcpSessionRuntime runtime = sessionFactory.create(sessionId, cwd, clientMcp, approver, sessionStore);
        ManagedSession managed = new ManagedSession(sessionId, cwd, runtime);
        sessionRef.set(managed);
        return managed;
    }

    /**
     * 将 {@link ToolApprover} 桥接为 Agent -> Client 双向 JSON-RPC {@code session/request_permission} 请求。
     * 严格遵循 fail-closed 原则：任何拒绝、取消、未知 {@code optionId}、错误或超时均映射为 {@link ApprovalDecision#DENY}。
     */
    private ApprovalDecision requestClientPermission(ManagedSession session, ApprovalRequest request) {
        if (session == null) {
            return ApprovalDecision.DENY;
        }
        ActiveTurn turn = session.activeTurn();
        if (turn != null && turn.isCancelled()) {
            return ApprovalDecision.DENY;
        }

        long reqId = nextOutgoingId.incrementAndGet();
        String key = "n:" + reqId;
        String toolCallId = (request.toolUseId() == null || request.toolUseId().isBlank())
                ? "perm-call-" + reqId
                : request.toolUseId();

        ObjectNode toolCall = JSON.createObjectNode();
        toolCall.put("toolCallId", toolCallId);
        toolCall.put("title", request.summary() == null ? request.toolName() : request.summary());
        toolCall.put("kind", AcpProtocol.toolKind(request.toolName(), request.risk().name()));
        toolCall.set("rawInput", request.input() == null ? JsonNodeFactory.instance.objectNode() : request.input().deepCopy());

        ObjectNode params = JSON.createObjectNode();
        params.put("sessionId", session.sessionId());
        params.set("toolCall", toolCall);
        params.set("options", AcpProtocol.buildPermissionOptions(JSON));

        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pendingResponses.put(key, future);
        if (turn != null) {
            turn.registerPermission(future);
        }

        try {
            if (turn != null && turn.isCancelled()) {
                return ApprovalDecision.DENY;
            }
            sendRequest(reqId, "session/request_permission", params);
            JsonNode response = future.get(config.permissionTimeout().toMillis(), TimeUnit.MILLISECONDS);
            if (turn != null && turn.isCancelled()) {
                return ApprovalDecision.DENY;
            }
            return parsePermissionDecision(response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ApprovalDecision.DENY;
        } catch (TimeoutException | ExecutionException | CancellationException e) {
            return ApprovalDecision.DENY;
        } finally {
            pendingResponses.remove(key);
            if (turn != null) {
                turn.unregisterPermission(future);
            }
        }
    }

    static ApprovalDecision parsePermissionDecision(JsonNode response) {
        if (response == null || !response.isObject() || response.has("error")) {
            return ApprovalDecision.DENY;
        }
        JsonNode outcome = response.path("result").path("outcome");
        if (!outcome.isObject()) {
            return ApprovalDecision.DENY;
        }
        String outcomeType = outcome.path("outcome").asText("");
        if (!"selected".equals(outcomeType)) {
            return ApprovalDecision.DENY;
        }
        String optionId = outcome.path("optionId").asText("");
        return switch (optionId) {
            case AcpProtocol.OPTION_ALLOW_ONCE -> ApprovalDecision.ALLOW_ONCE;
            case AcpProtocol.OPTION_ALLOW_ALWAYS -> ApprovalDecision.ALLOW_SESSION;
            default -> ApprovalDecision.DENY;
        };
    }

    private void replaySessionHistory(String sessionId, List<Message> messages) {
        for (Message message : messages) {
            switch (message) {
                case Message.UserMessage(String text) -> {
                    if (text != null && !text.isEmpty()) {
                        sendMessageChunk(sessionId, "user_message_chunk", text);
                    }
                }
                case Message.AssistantMessage assistant -> {
                    if (!assistant.message().isEmpty()) {
                        sendMessageChunk(sessionId, "agent_message_chunk", assistant.message());
                    }
                }
                default -> {
                    // SystemMessage 与 ToolResults 不作为文本气泡回放
                }
            }
        }
    }

    private void sendMessageChunk(String sessionId, String updateType, String text) {
        ObjectNode content = JSON.createObjectNode();
        content.put("type", "text");
        content.put("text", text);

        ObjectNode update = JSON.createObjectNode();
        update.put("sessionUpdate", updateType);
        update.set("content", content);

        sendSessionUpdate(sessionId, update);
    }

    private void sendToolCallUpdateBefore(String sessionId, AgentEvent event) {
        Map<String, Object> data = event.data();
        String toolName = String.valueOf(data.getOrDefault("tool", "unknown"));
        String toolCallId = String.valueOf(data.getOrDefault("toolUseId", ""));
        String risk = String.valueOf(data.getOrDefault("risk", ""));
        String title = data.containsKey("summary") ? String.valueOf(data.get("summary")) : toolName;
        JsonNode rawInput = (data.get("input") instanceof JsonNode jn)
                ? jn.deepCopy()
                : JsonNodeFactory.instance.objectNode();

        ObjectNode update = JSON.createObjectNode();
        update.put("sessionUpdate", "tool_call");
        update.put("toolCallId", toolCallId);
        update.put("title", title);
        update.put("name", toolName);
        update.put("kind", AcpProtocol.toolKind(toolName, risk));
        update.put("status", "pending");
        update.set("rawInput", rawInput);

        sendSessionUpdate(sessionId, update);
    }

    private void sendToolCallUpdateAfter(String sessionId, AgentEvent event) {
        Map<String, Object> data = event.data();
        String toolCallId = String.valueOf(data.getOrDefault("toolUseId", ""));
        boolean isError = Boolean.TRUE.equals(data.get("error"));
        String outputPreview = data.containsKey("outputPreview")
                ? String.valueOf(data.get("outputPreview"))
                : (isError ? String.valueOf(data.getOrDefault("reason", "Tool failed")) : "");

        ObjectNode textNode = JSON.createObjectNode();
        textNode.put("type", "text");
        textNode.put("text", outputPreview);

        ObjectNode contentWrapper = JSON.createObjectNode();
        contentWrapper.put("type", "content");
        contentWrapper.set("content", textNode);

        ArrayNode contentArray = JSON.createArrayNode();
        contentArray.add(contentWrapper);

        ObjectNode update = JSON.createObjectNode();
        update.put("sessionUpdate", "tool_call_update");
        update.put("toolCallId", toolCallId);
        update.put("status", isError ? "failed" : "completed");
        update.set("content", contentArray);

        sendSessionUpdate(sessionId, update);
    }

    private void sendSessionUpdate(String sessionId, ObjectNode update) {
        ObjectNode params = JSON.createObjectNode();
        params.put("sessionId", sessionId);
        params.set("update", update);
        sendNotification("session/update", params);
    }

    private void sendStopReason(JsonNode requestId, String stopReason) {
        if (requestId == null) {
            return;
        }
        ObjectNode result = JSON.createObjectNode();
        result.put("stopReason", stopReason);
        sendResult(requestId, result);
    }

    private void sendRequest(long id, String method, JsonNode params) {
        ObjectNode frame = JSON.createObjectNode();
        frame.put("jsonrpc", AcpProtocol.JSONRPC_VERSION);
        frame.put("id", id);
        frame.put("method", method);
        frame.set("params", params);
        writeFrame(frame);
    }

    private void sendNotification(String method, JsonNode params) {
        ObjectNode frame = JSON.createObjectNode();
        frame.put("jsonrpc", AcpProtocol.JSONRPC_VERSION);
        frame.put("method", method);
        frame.set("params", params);
        writeFrame(frame);
    }

    private void sendResult(JsonNode id, JsonNode result) {
        ObjectNode frame = JSON.createObjectNode();
        frame.put("jsonrpc", AcpProtocol.JSONRPC_VERSION);
        frame.set("id", id);
        frame.set("result", result);
        writeFrame(frame);
    }

    private void sendErrorIfRequest(JsonNode id, int code, String message) {
        if (id != null) {
            sendError(id, code, message);
        }
    }

    private void sendError(JsonNode id, int code, String message) {
        ObjectNode err = JSON.createObjectNode();
        err.put("code", code);
        err.put("message", message == null ? "Unknown error" : message);

        ObjectNode frame = JSON.createObjectNode();
        frame.put("jsonrpc", AcpProtocol.JSONRPC_VERSION);
        if (id == null) {
            frame.putNull("id");
        } else {
            frame.set("id", id);
        }
        frame.set("error", err);
        writeFrame(frame);
    }

    private void writeFrame(ObjectNode frame) {
        String encoded;
        try {
            encoded = JSON.writeValueAsString(frame);
        } catch (JsonProcessingException e) {
            logErr("序列化 JSON-RPC 帧失败：" + e.getMessage());
            return;
        }
        boolean wasInterrupted = Thread.interrupted();
        try {
            writerExecutor.submit(() -> {
                out.print(encoded);
                out.print('\n');
                out.flush();
            }).get();
        } catch (InterruptedException e) {
            wasInterrupted = true;
        } catch (ExecutionException | RejectedExecutionException e) {
            logErr("写入 JSON-RPC 帧失败：" + safeMessage(e));
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Path resolveWorkspaceDir(String rawCwd) throws IOException {
        Path candidate;
        if (rawCwd == null || rawCwd.isBlank()) {
            candidate = config.defaultWorkspace();
        } else {
            try {
                candidate = Path.of(rawCwd.trim()).toAbsolutePath().normalize();
            } catch (InvalidPathException e) {
                throw new IllegalArgumentException("无效的 cwd 路径：" + rawCwd);
            }
        }
        if (!Files.exists(candidate) || !Files.isDirectory(candidate)) {
            throw new IllegalArgumentException("cwd 不是有效目录：" + candidate);
        }
        return candidate.toRealPath();
    }

    private SessionStore resolveSessionStore(Path workspaceDir) {
        Path dir = config.sessionDir() != null
                ? config.sessionDir()
                : workspaceDir.resolve(".agent").resolve("sessions");
        return new SessionStore(dir);
    }

    private void shutdown() {
        for (ManagedSession session : activeSessions.values()) {
            session.cancelActiveTurn();
        }
        for (CompletableFuture<JsonNode> pending : pendingResponses.values()) {
            pending.complete(CANCELLED_PERMISSION_SENTINEL);
        }
        pendingResponses.clear();

        promptExecutor.shutdownNow();
        try {
            promptExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        writerExecutor.shutdown();
        try {
            writerExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        for (ManagedSession session : activeSessions.values()) {
            session.close();
        }
        activeSessions.clear();
    }

    private void logErr(String message) {
        config.logErr().println("[acp] " + message);
    }

    private static String safeMessage(Throwable t) {
        return t.getMessage() == null || t.getMessage().isBlank()
                ? t.getClass().getSimpleName()
                : t.getMessage();
    }

    private static ObjectNode buildCancelledPermissionSentinel() {
        ObjectNode outcome = JsonNodeFactory.instance.objectNode();
        outcome.put("outcome", "cancelled");
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.set("outcome", outcome);
        ObjectNode frame = JsonNodeFactory.instance.objectNode();
        frame.set("result", result);
        return frame;
    }

    private record SessionListItem(String sessionId, String cwd, String title, String updatedAt) {
        SessionListItem {
            updatedAt = updatedAt == null || updatedAt.isBlank() ? Instant.EPOCH.toString() : updatedAt;
        }
    }

    private static final class ActiveTurn {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final Set<CompletableFuture<JsonNode>> pendingPermissions = ConcurrentHashMap.newKeySet();
        private volatile Thread workerThread;

        boolean isCancelled() {
            return cancelled.get();
        }

        void attachThread(Thread thread) {
            this.workerThread = thread;
            if (cancelled.get() && thread != null) {
                thread.interrupt();
            }
        }

        void registerPermission(CompletableFuture<JsonNode> future) {
            pendingPermissions.add(future);
            if (cancelled.get()) {
                future.complete(CANCELLED_PERMISSION_SENTINEL);
            }
        }

        void unregisterPermission(CompletableFuture<JsonNode> future) {
            pendingPermissions.remove(future);
        }

        void cancel() {
            cancelled.set(true);
            for (CompletableFuture<JsonNode> future : pendingPermissions) {
                future.complete(CANCELLED_PERMISSION_SENTINEL);
            }
            Thread t = workerThread;
            if (t != null) {
                t.interrupt();
            }
        }
    }

    private static final class ManagedSession implements AutoCloseable {
        private final String sessionId;
        private final Path cwd;
        private final AcpSessionRuntime runtime;
        private final AtomicReference<ActiveTurn> activeTurnRef = new AtomicReference<>();

        ManagedSession(String sessionId, Path cwd, AcpSessionRuntime runtime) {
            this.sessionId = sessionId;
            this.cwd = cwd;
            this.runtime = runtime;
        }

        String sessionId() {
            return sessionId;
        }

        Path cwd() {
            return cwd;
        }

        AcpSessionRuntime runtime() {
            return runtime;
        }

        ActiveTurn activeTurn() {
            return activeTurnRef.get();
        }

        boolean tryBeginTurn(ActiveTurn turn) {
            return activeTurnRef.compareAndSet(null, turn);
        }

        void clearActiveTurn(ActiveTurn turn) {
            activeTurnRef.compareAndSet(turn, null);
        }

        void cancelActiveTurn() {
            ActiveTurn turn = activeTurnRef.get();
            if (turn != null) {
                turn.cancel();
            }
        }

        @Override
        public void close() {
            runtime.close();
        }
    }
}
