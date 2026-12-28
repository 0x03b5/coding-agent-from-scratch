package io.github.x03b5.agent.subagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.x03b5.agent.dto.ToolSchema;
import io.github.x03b5.agent.tools.AgentTool;
import io.github.x03b5.agent.tools.ToolRisk;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 并发调度多个隔离子代理任务（{@code run_parallel_tasks}）。
 *
 * <p>通过覆写 {@link #rawInputSchema()} 提供嵌套数组对象（{@code tasks: array of objects}）的完整 JSON Schema，
 * 以便 OpenAI Chat / OpenAI Responses / Anthropic 三大协议均可精确传递结构化参数约束。
 */
public final class RunParallelTasksTool implements AgentTool {
    public static final String TOOL_NAME = "run_parallel_tasks";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ToolSchema FALLBACK_SCHEMA = new ToolSchema("object", Map.of(), List.of("tasks"), false);
    private static final ObjectNode RAW_SCHEMA = buildRawSchema();

    private final TaskScheduler scheduler;

    public RunParallelTasksTool(TaskScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler 不能为空");
    }

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "使用有界并发调度多个独立子代理任务（1~8 项，按原顺序返回且单个失败不影响其他任务）。";
    }

    @Override
    public ToolSchema inputSchema() {
        return FALLBACK_SCHEMA;
    }

    @Override
    public JsonNode rawInputSchema() {
        return RAW_SCHEMA;
    }

    @Override
    public ToolRisk risk() {
        return ToolRisk.READ_ONLY;
    }

    @Override
    public String execute(JsonNode input) throws IOException {
        if (input == null || !input.isObject()) {
            throw new IllegalArgumentException("run_parallel_tasks 参数必须是 JSON 对象");
        }
        JsonNode tasksNode = input.get("tasks");
        if (tasksNode == null || !tasksNode.isArray() || tasksNode.isEmpty()) {
            throw new IllegalArgumentException("tasks 必须是非空数组");
        }
        if (tasksNode.size() > TaskScheduler.MAX_TASKS_PER_BATCH) {
            throw new IllegalArgumentException("tasks 数量不能超过 " + TaskScheduler.MAX_TASKS_PER_BATCH);
        }

        List<SubAgentTask> tasks = new ArrayList<>(tasksNode.size());
        for (int i = 0; i < tasksNode.size(); i++) {
            JsonNode item = tasksNode.get(i);
            if (!item.isObject()) {
                throw new IllegalArgumentException("tasks[" + i + "] 必须是 JSON 对象");
            }
            String id = item.path("id").asText("");
            if (id.isBlank()) {
                id = "task-" + (i + 1);
            }
            String role = item.path("role").asText(SubAgentTask.DEFAULT_ROLE);
            String taskText = item.path("task").asText("");
            if (taskText.isBlank()) {
                throw new IllegalArgumentException("tasks[" + i + "] 缺少必填字段 task");
            }
            boolean allowWrite = item.path("allow_write").asBoolean(false);
            int maxSteps = item.has("max_steps") && item.get("max_steps").isIntegralNumber()
                    ? item.get("max_steps").asInt()
                    : SubAgentTask.DEFAULT_MAX_STEPS;
            tasks.add(new SubAgentTask(id, role, taskText, allowWrite, maxSteps));
        }

        Integer concurrencyOverride = null;
        if (input.has("max_concurrency") && !input.get("max_concurrency").isNull()) {
            if (!input.get("max_concurrency").isIntegralNumber()) {
                throw new IllegalArgumentException("max_concurrency 必须是整数");
            }
            concurrencyOverride = input.get("max_concurrency").asInt();
        }

        List<SubAgentResult> results = scheduler.runParallel(tasks, concurrencyOverride);
        int succeeded = 0;
        ArrayNode resultArray = JSON.createArrayNode();
        for (SubAgentResult result : results) {
            if (result.success()) {
                succeeded++;
            }
            resultArray.add(DelegateTaskTool.toJson(result));
        }

        ObjectNode summary = JSON.createObjectNode();
        summary.put("total", results.size());
        summary.put("succeeded", succeeded);
        summary.put("failed", results.size() - succeeded);
        summary.put("max_concurrency", concurrencyOverride == null
                ? scheduler.maxConcurrency()
                : TaskScheduler.clampConcurrency(concurrencyOverride));
        summary.set("results", resultArray);
        return JSON.writeValueAsString(summary);
    }

    private static ObjectNode buildRawSchema() {
        ObjectNode itemProps = JSON.createObjectNode();
        itemProps.set("id", JSON.createObjectNode().put("type", "string").put("description", "子任务唯一标识"));
        ObjectNode roleProp = JSON.createObjectNode();
        roleProp.put("type", "string");
        roleProp.put("description", "子代理角色（默认 research）");
        roleProp.set("enum", JSON.createArrayNode()
                .add(SubAgentTask.ROLE_RESEARCH)
                .add(SubAgentTask.ROLE_REVIEWER)
                .add(SubAgentTask.ROLE_IMPLEMENTER));
        itemProps.set("role", roleProp);
        itemProps.set("task", JSON.createObjectNode().put("type", "string").put("description", "子任务描述"));
        itemProps.set("allow_write", JSON.createObjectNode().put("type", "boolean").put("description", "是否允许写入/命令工具（默认 false）"));
        itemProps.set("max_steps", JSON.createObjectNode().put("type", "integer").put("description", "子代理最大步数（默认 6，上限 8）"));

        ObjectNode itemSchema = JSON.createObjectNode();
        itemSchema.put("type", "object");
        itemSchema.set("properties", itemProps);
        itemSchema.set("required", JSON.createArrayNode().add("id").add("task"));
        itemSchema.put("additionalProperties", false);

        ObjectNode tasksProp = JSON.createObjectNode();
        tasksProp.put("type", "array");
        tasksProp.put("description", "要并发执行的子任务列表（1~8 项）");
        tasksProp.put("minItems", 1);
        tasksProp.put("maxItems", TaskScheduler.MAX_TASKS_PER_BATCH);
        tasksProp.set("items", itemSchema);

        ObjectNode rootProps = JSON.createObjectNode();
        rootProps.set("tasks", tasksProp);
        rootProps.set("max_concurrency", JSON.createObjectNode()
                .put("type", "integer")
                .put("description", "本次调度的最大并发数（默认跟随调度器配置，上限 5）"));

        ObjectNode root = JSON.createObjectNode();
        root.put("type", "object");
        root.set("properties", rootProps);
        root.set("required", JSON.createArrayNode().add("tasks"));
        root.put("additionalProperties", false);
        return root;
    }
}
