package io.github.x03b5.agent;

import java.util.List;

/**
 * 可持久化的会话快照，对应磁盘上的 {@code <sessionId>.json} 文件。
 */
public record SessionRecord(
        int version,
        String sessionId,
        String protocol,
        String model,
        String createdAt,
        String updatedAt,
        List<Message> messages,
        SessionUsage usage,
        int compactions) {
    public static final int CURRENT_VERSION = 1;

    public SessionRecord {
        if (version != CURRENT_VERSION) {
            throw new IllegalArgumentException("不支持的会话版本：" + version);
        }
        sessionId = SessionStore.validateSessionId(sessionId);
        protocol = (protocol == null || protocol.isBlank()) ? "unknown" : protocol;
        model = (model == null || model.isBlank()) ? "unknown" : model;
        createdAt = createdAt == null ? "" : createdAt;
        updatedAt = updatedAt == null ? "" : updatedAt;
        messages = messages == null ? List.of() : List.copyOf(messages);
        usage = usage == null ? SessionUsage.ZERO : usage;
        compactions = Math.max(0, compactions);
    }
}
