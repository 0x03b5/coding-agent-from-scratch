package io.github.x03b5.agent;

/**
 * 工具调用审计日志接口。
 */
@FunctionalInterface
public interface AuditLogger {
    AuditLogger NOOP = event -> {};

    void log(AuditEvent event);
}
