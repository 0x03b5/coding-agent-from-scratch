package io.github.x03b5.agent.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 加载并执行外部声明式 Shell Hook（如 {@code <workspaceRoot>/.agent/hooks.json} 或 {@code --hooks <file>}）。
 *
 * <p>约定：
 * <ul>
 *   <li>通过进程 stdin 传入 JSON 上下文并在 {@code workspaceRoot} 中执行命令；</li>
 *   <li>{@code before_tool}：exit 0 放行（若 stdout 为 JSON 且含 {@code {"decision":"block","reason":"..."}} 则拦截；含 {@code args} 对象可改写输入），
 *       exit 2 拦截并以 stderr（或 stdout）作为原因，其他非 0 或超时均 fail-open；</li>
 *   <li>{@code after_tool}：exit 0 且 stdout 为 JSON 含 {@code {"output":"..."}} 时替换输出，其他情况保持原输出（fail-open）。</li>
 * </ul>
 */
public final class ShellHookLoader {
    public static final int DEFAULT_TIMEOUT_SECONDS = 5;
    public static final int MAX_TIMEOUT_SECONDS = 60;
    private static final int MAX_CAPTURE_BYTES = 64 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    public record HookSpec(String matcher, String command, int timeoutSeconds) {
        public HookSpec {
            matcher = (matcher == null || matcher.isBlank()) ? "*" : matcher.trim();
            if (command == null || command.isBlank()) {
                throw new IllegalArgumentException("Shell Hook 的 command 不能为空");
            }
            timeoutSeconds = timeoutSeconds <= 0
                    ? DEFAULT_TIMEOUT_SECONDS
                    : Math.min(timeoutSeconds, MAX_TIMEOUT_SECONDS);
        }

        public boolean matches(String toolName) {
            return "*".equals(matcher) || matcher.equals(toolName);
        }
    }

    public record LoadResult(Path source, int beforeCount, int afterCount) {
        public int totalCount() {
            return beforeCount + afterCount;
        }
    }

    private record ProcessOutput(boolean timedOut, int exitCode, String stdout, String stderr) {
    }

    private ShellHookLoader() {
    }

    /** 若工作目录存在 {@code .agent/hooks.json} 则自动加载并注册到 {@link HookRegistry}。 */
    public static Optional<LoadResult> loadDefaultIfPresent(Path workspaceRoot, HookRegistry registry)
            throws IOException {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot 不能为空");
        Path defaultFile = workspaceRoot.resolve(".agent").resolve("hooks.json");
        if (!Files.isRegularFile(defaultFile)) {
            return Optional.empty();
        }
        return Optional.of(load(defaultFile, workspaceRoot, registry));
    }

    /** 从指定 JSON 文件加载 Shell Hook 并注册到 {@link HookRegistry}。 */
    public static LoadResult load(Path hooksFile, Path workspaceRoot, HookRegistry registry) throws IOException {
        Objects.requireNonNull(hooksFile, "hooksFile 不能为空");
        Objects.requireNonNull(workspaceRoot, "workspaceRoot 不能为空");
        Objects.requireNonNull(registry, "registry 不能为空");

        Path normalizedFile = hooksFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalizedFile)) {
            throw new IOException("Hook 配置文件不存在：" + normalizedFile);
        }

        JsonNode root = JSON.readTree(Files.readString(normalizedFile, StandardCharsets.UTF_8));
        if (root == null || !root.isObject()) {
            throw new IOException("Hook 配置文件必须是 JSON 对象：" + normalizedFile);
        }

        List<HookSpec> beforeSpecs = parseSpecs(root.get("before_tool"), "before_tool");
        List<HookSpec> afterSpecs = parseSpecs(root.get("after_tool"), "after_tool");

        Path normalizedWorkspace = workspaceRoot.toAbsolutePath().normalize();
        for (HookSpec spec : beforeSpecs) {
            registry.addBeforeToolHook(createBeforeHook(spec, normalizedWorkspace));
        }
        for (HookSpec spec : afterSpecs) {
            registry.addAfterToolHook(createAfterHook(spec, normalizedWorkspace));
        }

        return new LoadResult(normalizedFile, beforeSpecs.size(), afterSpecs.size());
    }

    private static List<HookSpec> parseSpecs(JsonNode arrayNode, String fieldName) throws IOException {
        if (arrayNode == null || arrayNode.isNull()) {
            return List.of();
        }
        if (!arrayNode.isArray()) {
            throw new IOException("Hook 配置字段 " + fieldName + " 必须是数组");
        }
        List<HookSpec> specs = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            if (!item.isObject()) {
                throw new IOException("Hook 配置项必须是 JSON 对象：" + fieldName);
            }
            String matcher = item.path("matcher").asText("*");
            String command = item.path("command").asText("");
            if (command.isBlank()) {
                throw new IOException("Hook 配置缺少非空 command 字段：" + fieldName);
            }
            int timeout = item.has("timeout_seconds") && item.get("timeout_seconds").isIntegralNumber()
                    ? item.get("timeout_seconds").asInt()
                    : DEFAULT_TIMEOUT_SECONDS;
            specs.add(new HookSpec(matcher, command, timeout));
        }
        return specs;
    }

    private static BeforeToolHook createBeforeHook(HookSpec spec, Path workspaceRoot) {
        return ctx -> {
            if (!spec.matches(ctx.toolName())) {
                return HookDecision.allow();
            }
            ObjectNode payload = JSON.createObjectNode();
            payload.put("event", "before_tool");
            payload.put("session_id", ctx.sessionId() == null ? "" : ctx.sessionId());
            payload.put("step", ctx.step());
            payload.put("tool_name", ctx.toolName());
            payload.put("risk", ctx.risk() == null ? "" : ctx.risk().name());
            payload.set("args", ctx.input() == null ? JSON.createObjectNode() : ctx.input());

            ProcessOutput out = runProcess(spec, workspaceRoot, payload.toString());
            if (out == null || out.timedOut()) {
                return HookDecision.allow();
            }
            if (out.exitCode() == 2) {
                String reason = !out.stderr().isBlank() ? out.stderr().trim()
                        : (!out.stdout().isBlank() ? out.stdout().trim() : "外部 Hook 拦截（exit 2）");
                return HookDecision.block(reason);
            }
            if (out.exitCode() == 0) {
                String trimmed = out.stdout().trim();
                if (!trimmed.isEmpty()) {
                    try {
                        JsonNode response = JSON.readTree(trimmed);
                        if (response != null && response.isObject()) {
                            String decision = response.path("decision").asText("");
                            if ("block".equalsIgnoreCase(decision)) {
                                String reason = response.path("reason").asText("外部 Hook 拦截");
                                return HookDecision.block(reason);
                            }
                            if (response.has("args") && response.get("args").isObject()) {
                                return HookDecision.allowWithInput(response.get("args"));
                            }
                        }
                    } catch (IOException ignored) {
                        // stdout 不是 JSON 时按普通放行处理。
                    }
                }
                return HookDecision.allow();
            }
            // 其他非零退出码均采用 fail-open，避免阻断 Agent 运行。
            return HookDecision.allow();
        };
    }

    private static AfterToolHook createAfterHook(HookSpec spec, Path workspaceRoot) {
        return ctx -> {
            if (!spec.matches(ctx.toolName())) {
                return ctx.output();
            }
            ObjectNode payload = JSON.createObjectNode();
            payload.put("event", "after_tool");
            payload.put("session_id", ctx.sessionId() == null ? "" : ctx.sessionId());
            payload.put("step", ctx.step());
            payload.put("tool_name", ctx.toolName());
            payload.put("risk", ctx.risk() == null ? "" : ctx.risk().name());
            payload.set("args", ctx.input() == null ? JSON.createObjectNode() : ctx.input());
            payload.put("output", ctx.output() == null ? "" : ctx.output());
            payload.put("error", ctx.error());
            payload.put("duration_ms", ctx.durationMs());

            ProcessOutput out = runProcess(spec, workspaceRoot, payload.toString());
            if (out == null || out.timedOut() || out.exitCode() != 0) {
                return ctx.output();
            }
            String trimmed = out.stdout().trim();
            if (trimmed.isEmpty()) {
                return ctx.output();
            }
            try {
                JsonNode response = JSON.readTree(trimmed);
                if (response != null && response.isObject() && response.has("output") && response.get("output").isTextual()) {
                    return response.get("output").asText();
                }
            } catch (IOException ignored) {
                // 非 JSON 输出保持原输出。
            }
            return ctx.output();
        };
    }

    private static ProcessOutput runProcess(HookSpec spec, Path workspaceRoot, String stdinPayload) {
        Process process;
        try {
            process = new ProcessBuilder("/bin/sh", "-c", spec.command())
                    .directory(workspaceRoot.toFile())
                    .start();
        } catch (IOException e) {
            return null;
        }

        var stdoutBuf = new ByteArrayOutputStream();
        var stderrBuf = new ByteArrayOutputStream();
        Thread outReader = Thread.ofVirtual().start(() -> drainStream(process.getInputStream(), stdoutBuf));
        Thread errReader = Thread.ofVirtual().start(() -> drainStream(process.getErrorStream(), stderrBuf));

        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(stdinPayload.getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        } catch (IOException ignored) {
            // 子进程提前退出不读取 stdin 时可能抛出 broken pipe，安全忽略。
        }

        boolean finished;
        try {
            finished = process.waitFor(spec.timeoutSeconds(), TimeUnit.SECONDS);
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            outReader.join(1000);
            errReader.join(1000);
        } catch (InterruptedException e) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return new ProcessOutput(true, -1, "", "");
        }

        String stdout = stdoutBuf.toString(StandardCharsets.UTF_8);
        String stderr = stderrBuf.toString(StandardCharsets.UTF_8);
        return new ProcessOutput(!finished, finished ? process.exitValue() : -1, stdout, stderr);
    }

    private static void drainStream(InputStream in, ByteArrayOutputStream target) {
        byte[] buf = new byte[4096];
        try (in) {
            int n;
            while ((n = in.read(buf)) != -1) {
                int remaining = MAX_CAPTURE_BYTES - target.size();
                if (remaining > 0) {
                    target.write(buf, 0, Math.min(n, remaining));
                }
            }
        } catch (IOException ignored) {
            // 进程被强制终止时管道关闭属预期行为。
        }
    }
}
