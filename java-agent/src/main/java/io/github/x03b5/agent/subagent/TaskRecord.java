package io.github.x03b5.agent.subagent;

import io.github.x03b5.agent.Usage;

/**
 * 用于 {@code /tasks} 展示的子代理任务历史记录。
 */
public record TaskRecord(
        String id,
        String role,
        String task,
        boolean allowWrite,
        boolean success,
        String summary,
        String error,
        Usage usage,
        long durationMs,
        String startedAt,
        String finishedAt) {

    public TaskRecord {
        id = id == null ? "" : id;
        role = role == null ? SubAgentTask.DEFAULT_ROLE : role;
        task = task == null ? "" : task;
        summary = summary == null ? "" : summary;
        error = error == null ? "" : error;
        usage = usage == null ? Usage.ZERO : usage;
        durationMs = Math.max(0, durationMs);
        startedAt = startedAt == null ? "" : startedAt;
        finishedAt = finishedAt == null ? "" : finishedAt;
    }

    public String format() {
        String status = success ? "OK" : "FAILED";
        String mode = allowWrite ? "rw" : "ro";
        String detail = success ? summary : error;
        return String.format(
                "[%s] id=%s role=%s(%s) tokens=%d duration=%dms | %s",
                status,
                id,
                role,
                mode,
                usage.totalTokens(),
                durationMs,
                truncate(detail.isBlank() ? task : detail, 120));
    }

    private static String truncate(String text, int maxLen) {
        String singleLine = text.replaceAll("\\s+", " ").trim();
        if (singleLine.length() <= maxLen) {
            return singleLine;
        }
        return singleLine.substring(0, maxLen - 3) + "...";
    }
}
