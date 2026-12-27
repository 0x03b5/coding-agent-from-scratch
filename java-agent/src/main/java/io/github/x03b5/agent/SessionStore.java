package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.github.x03b5.agent.Message.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 基于本地 JSON 文件的会话持久化仓库，提供严格的 sessionId 校验与原子写入。
 */
public final class SessionStore {
    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,64}$");
    private static final DateTimeFormatter ID_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = SdkSupport.JSON.copy()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final Path directory;

    public SessionStore(Path directory) {
        Objects.requireNonNull(directory, "sessionDir 不能为空");
        this.directory = directory.toAbsolutePath().normalize();
    }

    public Path directory() {
        return directory;
    }

    public static String validateSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        if (!SESSION_ID_PATTERN.matcher(sessionId).matches()
                || sessionId.equals(".")
                || sessionId.equals("..")
                || sessionId.contains("..")) {
            throw new IllegalArgumentException(
                    "非法 sessionId（仅允许 1-64 位字母、数字、'.'、'_'、'-'，且不能包含 '..'）：" + sessionId);
        }
        return sessionId;
    }

    public static String generateSessionId() {
        int suffix = RANDOM.nextInt(0x10000);
        return ID_TIME_FORMAT.format(Instant.now()) + "-" + String.format("%04x", suffix);
    }

    public Path sessionFile(String sessionId) {
        String validId = validateSessionId(sessionId);
        Path target = directory.resolve(validId + ".json").normalize();
        if (!target.startsWith(directory)) {
            throw new IllegalArgumentException("非法 sessionId 路径：" + sessionId);
        }
        return target;
    }

    public Path save(SessionRecord record) throws IOException {
        Objects.requireNonNull(record, "record 不能为空");
        Path target = sessionFile(record.sessionId());
        Files.createDirectories(directory);
        String payload = JSON.writeValueAsString(StoredSession.from(record)) + "\n";

        Path tempFile = Files.createTempFile(directory, "." + record.sessionId() + "-", ".tmp");
        boolean moved = false;
        try {
            Files.writeString(tempFile, payload, StandardCharsets.UTF_8);
            try {
                Files.move(tempFile, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            return target;
        } finally {
            if (!moved) {
                Files.deleteIfExists(tempFile);
            }
        }
    }

    public Optional<SessionRecord> load(String sessionId) throws IOException {
        Path target = sessionFile(sessionId);
        if (!Files.exists(target)) {
            return Optional.empty();
        }
        return Optional.of(readFile(target));
    }

    public Optional<SessionRecord> findLatest() throws IOException {
        if (!Files.isDirectory(directory)) {
            return Optional.empty();
        }
        List<LoadedEntry> entries = loadAllValidEntries();
        if (entries.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(entries.getFirst().record());
    }

    public List<SessionSummary> list() throws IOException {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        List<LoadedEntry> entries = loadAllValidEntries();
        List<SessionSummary> summaries = new ArrayList<>(entries.size());
        for (LoadedEntry entry : entries) {
            SessionRecord r = entry.record();
            summaries.add(new SessionSummary(
                    r.sessionId(),
                    r.protocol(),
                    r.model(),
                    r.updatedAt(),
                    r.messages().size(),
                    r.usage().totalTokens(),
                    r.compactions()));
        }
        return List.copyOf(summaries);
    }

    private List<LoadedEntry> loadAllValidEntries() throws IOException {
        List<LoadedEntry> entries = new ArrayList<>();
        try (var stream = Files.list(directory)) {
            for (Path file : stream.toList()) {
                if (!Files.isRegularFile(file)) continue;
                String name = file.getFileName().toString();
                if (!name.endsWith(".json") || name.startsWith(".")) continue;
                try {
                    SessionRecord record = readFile(file);
                    Instant sortTime = parseSortTime(record.updatedAt(), file);
                    entries.add(new LoadedEntry(record, sortTime));
                } catch (IOException | IllegalArgumentException ignored) {
                    // 跳过损坏或非会话格式的 JSON 文件，不影响其他会话列举与恢复
                }
            }
        }
        entries.sort(Comparator.comparing(LoadedEntry::sortTime).reversed()
                .thenComparing(e -> e.record().sessionId(), Comparator.reverseOrder()));
        return entries;
    }

    private SessionRecord readFile(Path file) throws IOException {
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        StoredSession stored = JSON.readValue(raw, StoredSession.class);
        if (stored == null) {
            throw new IOException("会话文件为空：" + file.getFileName());
        }
        return stored.toRecord();
    }

    private static Instant parseSortTime(String updatedAt, Path file) {
        if (updatedAt != null && !updatedAt.isBlank()) {
            try {
                return Instant.parse(updatedAt);
            } catch (DateTimeParseException ignored) {
            }
        }
        try {
            return Files.getLastModifiedTime(file).toInstant();
        } catch (IOException ignored) {
            return Instant.EPOCH;
        }
    }

    private record LoadedEntry(SessionRecord record, Instant sortTime) {
    }

    private record StoredSession(
            int version,
            String sessionId,
            String protocol,
            String model,
            String createdAt,
            String updatedAt,
            List<StoredMessage> messages,
            SessionUsage usage,
            int compactions) {
        static StoredSession from(SessionRecord record) {
            List<StoredMessage> storedMessages = new ArrayList<>(record.messages().size());
            for (Message message : record.messages()) {
                storedMessages.add(StoredMessage.from(message));
            }
            return new StoredSession(
                    record.version(),
                    record.sessionId(),
                    record.protocol(),
                    record.model(),
                    record.createdAt(),
                    record.updatedAt(),
                    storedMessages,
                    record.usage(),
                    record.compactions());
        }

        SessionRecord toRecord() throws IOException {
            if (version != SessionRecord.CURRENT_VERSION) {
                throw new IOException("不支持的会话文件版本：" + version);
            }
            List<Message> restored = new ArrayList<>();
            if (messages != null) {
                for (StoredMessage stored : messages) {
                    restored.add(stored.toMessage());
                }
            }
            try {
                return new SessionRecord(
                        version, sessionId, protocol, model, createdAt, updatedAt, restored, usage, compactions);
            } catch (IllegalArgumentException e) {
                throw new IOException("会话文件字段无效：" + e.getMessage(), e);
            }
        }
    }

    private record StoredMessage(
            String role,
            String content,
            List<StoredToolCall> toolCalls,
            Usage usage,
            Long durationMs,
            List<StoredToolResult> results) {
        static StoredMessage from(Message message) {
            return switch (message) {
                case SystemMessage(String text) ->
                        new StoredMessage(Message.SYSTEM_ROLE, text, null, null, null, null);
                case UserMessage(String text) ->
                        new StoredMessage(Message.USER_ROLE, text, null, null, null, null);
                case AssistantMessage(String text, List<ToolCall> calls, Replay _, Usage u, long ms) -> {
                    List<StoredToolCall> storedCalls = calls.isEmpty() ? null : calls.stream()
                            .map(c -> new StoredToolCall(c.id(), c.name(), c.input()))
                            .toList();
                    Usage storedUsage = Usage.ZERO.equals(u) ? null : u;
                    Long storedMs = ms == 0 ? null : ms;
                    yield new StoredMessage(Message.ASSISTANT_ROLE, text, storedCalls, storedUsage, storedMs, null);
                }
                case ToolResults(List<ToolResult> toolResults) -> {
                    List<StoredToolResult> storedResults = toolResults.stream()
                            .map(r -> new StoredToolResult(r.toolUseId(), r.content(), r.error()))
                            .toList();
                    yield new StoredMessage("tool_results", null, null, null, null, storedResults);
                }
            };
        }

        Message toMessage() throws IOException {
            if (role == null) {
                throw new IOException("消息缺少 role 字段");
            }
            return switch (role) {
                case Message.SYSTEM_ROLE -> new SystemMessage(content == null ? "" : content);
                case Message.USER_ROLE -> new UserMessage(content == null ? "" : content);
                case Message.ASSISTANT_ROLE -> {
                    List<ToolCall> calls = new ArrayList<>();
                    if (toolCalls != null) {
                        for (StoredToolCall call : toolCalls) {
                            calls.add(ToolCall.from(call.id(), call.name(), call.input()));
                        }
                    }
                    yield new AssistantMessage(
                            content == null ? "" : content,
                            calls,
                            null,
                            usage == null ? Usage.ZERO : usage,
                            durationMs == null ? 0L : durationMs);
                }
                case "tool_results", Message.TOOL_ROLE -> {
                    List<ToolResult> restored = new ArrayList<>();
                    if (results != null) {
                        for (StoredToolResult r : results) {
                            restored.add(new ToolResult(
                                    r.toolUseId() == null ? "" : r.toolUseId(),
                                    r.content() == null ? "" : r.content(),
                                    r.error()));
                        }
                    }
                    yield new ToolResults(restored);
                }
                default -> throw new IOException("未知消息角色：" + role);
            };
        }
    }

    private record StoredToolCall(String id, String name, JsonNode input) {
    }

    private record StoredToolResult(String toolUseId, String content, boolean error) {
    }
}
