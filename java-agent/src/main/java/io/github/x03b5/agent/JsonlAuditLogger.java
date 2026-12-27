package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * 将工具审计事件以 JSONL（每行一条 JSON）追加写入本地文件。
 */
public final class JsonlAuditLogger implements AuditLogger {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path file;

    public JsonlAuditLogger(Path file) {
        this.file = Objects.requireNonNull(file, "审计日志路径不能为空").toAbsolutePath().normalize();
    }

    public Path file() {
        return file;
    }

    @Override
    public synchronized void log(AuditEvent event) {
        Objects.requireNonNull(event, "event 不能为空");
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String line = JSON.writeValueAsString(event) + System.lineSeparator();
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("写入审计日志失败：" + file, e);
        }
    }
}
