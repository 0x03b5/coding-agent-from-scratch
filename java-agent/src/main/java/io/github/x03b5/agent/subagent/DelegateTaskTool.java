package io.github.x03b5.agent.subagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.dto.ToolSchema;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.ToolRisk;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 委派单个任务给隔离的子代理执行（{@code delegate_task}）。
 *
 * <p>风险等级说明：本工具声明为 {@link ToolRisk#READ_ONLY}，因为默认 {@code allow_write=false}
 * 仅向子代理授予只读工具；即便显式传入 {@code allow_write=true}，子代理内部每次写入或 Shell 调用
 * 依然会强制经过父级 {@code ToolApprover}（默认 fail-closed）与共享 {@code safety-guard} Hook。
 */
public final class DelegateTaskTool implements AgentTool {
    public static final String TOOL_NAME = "delegate_task";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ToolSchema SCHEMA = buildSchema();

    private final TaskScheduler scheduler;

    public DelegateTaskTool(TaskScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler 不能为空");
    }

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "将一项聚焦子任务委派给隔离上下文的子代理执行（默认只读，无递归派生权限）。";
    }

    @Override
    public ToolSchema inputSchema() {
        return SCHEMA;
    }

    @Override
    public ToolRisk risk() {
        return ToolRisk.READ_ONLY;
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        if (input == null || !input.isObject()) {
            throw new IllegalArgumentException("delegate_task 参数必须是 JSON 对象");
        }
        String taskText = input.path("task").asText("");
        if (taskText.isBlank()) {
            throw new IllegalArgumentException("缺少必填参数 task");
        }
        String role = input.path("role").asText(SubAgentTask.DEFAULT_ROLE);
        boolean allowWrite = input.path("allow_write").asBoolean(false);
        int maxSteps = input.has("max_steps") && input.get("max_steps").isIntegralNumber()
                ? input.get("max_steps").asInt()
                : SubAgentTask.DEFAULT_MAX_STEPS;

        SubAgentTask task = new SubAgentTask(null, role, taskText, allowWrite, maxSteps);
        SubAgentResult result = scheduler.runSingle(task);
        return JSON.writeValueAsString(toJson(result));
    }

    static ObjectNode toJson(SubAgentResult result) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", result.id());
        node.put("role", result.role());
        node.put("success", result.success());
        node.put("output", result.output());
        if (!result.error().isBlank()) {
            node.put("error", result.error());
        }
        ObjectNode usage = JSON.createObjectNode();
        usage.put("input_tokens", result.usage().inputTokens());
        usage.put("output_tokens", result.usage().outputTokens());
        usage.put("total_tokens", result.usage().totalTokens());
        node.set("usage", usage);
        node.put("duration_ms", result.durationMs());
        return node;
    }

    private static ToolSchema buildSchema() {
        Map<String, ToolSchema.Property> props = new LinkedHashMap<>();
        props.put("task", new ToolSchema.Property("string", "委派给子代理的具体任务说明"));
        props.put("role", new ToolSchema.Property(
                "string",
                "子代理角色（默认 research）",
                List.of(SubAgentTask.ROLE_RESEARCH, SubAgentTask.ROLE_REVIEWER, SubAgentTask.ROLE_IMPLEMENTER)));
        props.put("allow_write", new ToolSchema.Property("boolean", "是否允许写入与 Shell 工具（默认 false；开启后仍走父级审批）"));
        props.put("max_steps", new ToolSchema.Property("integer", "子代理最大步数（默认 6，上限 8）"));
        return new ToolSchema("object", props, List.of("task"), false);
    }
}
