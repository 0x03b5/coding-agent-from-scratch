package io.github.x03b5.agent.subagent;

import java.util.Locale;
import java.util.UUID;

/**
 * 委派给子代理执行的单条任务定义。
 */
public record SubAgentTask(
        String id,
        String role,
        String task,
        boolean allowWrite,
        int maxSteps) {

    public static final String ROLE_RESEARCH = "research";
    public static final String ROLE_REVIEWER = "reviewer";
    public static final String ROLE_IMPLEMENTER = "implementer";
    public static final String DEFAULT_ROLE = ROLE_RESEARCH;
    public static final int DEFAULT_MAX_STEPS = 6;
    public static final int MAX_ALLOWED_STEPS = 8;

    public SubAgentTask {
        id = (id == null || id.isBlank())
                ? "task-" + UUID.randomUUID().toString().substring(0, 8)
                : id.trim();
        role = (role == null || role.isBlank())
                ? DEFAULT_ROLE
                : role.trim().toLowerCase(Locale.ROOT);
        if (task == null || task.isBlank()) {
            throw new IllegalArgumentException("子任务描述 task 不能为空");
        }
        task = task.trim();
        maxSteps = maxSteps <= 0
                ? DEFAULT_MAX_STEPS
                : Math.min(maxSteps, MAX_ALLOWED_STEPS);
    }

    public SubAgentTask(String id, String role, String task) {
        this(id, role, task, false, DEFAULT_MAX_STEPS);
    }
}
