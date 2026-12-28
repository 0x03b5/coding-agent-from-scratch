package io.github.x03b5.agent.subagent;

import io.github.x03b5.agent.Usage;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * 基于 Java 25 虚拟线程（{@link Executors#newVirtualThreadPerTaskExecutor()}）与 {@link Semaphore}
 * 的有界并发任务调度器。
 *
 * <p>特性：
 * <ul>
 *   <li>严格限制并发上限（默认 3，上限 5）；</li>
 *   <li>并发执行结果严格按输入任务顺序返回；</li>
 *   <li>故障隔离：单个子任务异常绝不会取消或拖垮同批次兄弟任务；</li>
 *   <li>维护线程安全的近期任务历史环形缓冲区，供 {@code /tasks} 查询。</li>
 * </ul>
 */
public final class TaskScheduler {
    public static final int DEFAULT_MAX_CONCURRENCY = 3;
    public static final int MAX_ALLOWED_CONCURRENCY = 5;
    public static final int MAX_TASKS_PER_BATCH = 8;
    public static final int DEFAULT_HISTORY_SIZE = 50;

    private final SubAgentRunner runner;
    private final int maxConcurrency;
    private final int historySize;
    private final Deque<TaskRecord> history;

    public TaskScheduler(SubAgentRunner runner) {
        this(runner, DEFAULT_MAX_CONCURRENCY, DEFAULT_HISTORY_SIZE);
    }

    public TaskScheduler(SubAgentRunner runner, int maxConcurrency) {
        this(runner, maxConcurrency, DEFAULT_HISTORY_SIZE);
    }

    public TaskScheduler(SubAgentRunner runner, int maxConcurrency, int historySize) {
        this.runner = Objects.requireNonNull(runner, "runner 不能为空");
        this.maxConcurrency = clampConcurrency(maxConcurrency);
        if (historySize < 1) {
            throw new IllegalArgumentException("historySize 必须大于等于 1");
        }
        this.historySize = historySize;
        this.history = new ArrayDeque<>(historySize);
    }

    public int maxConcurrency() {
        return maxConcurrency;
    }

    /** 同步执行单个委派任务并记录到任务历史。 */
    public SubAgentResult runSingle(SubAgentTask task) {
        Objects.requireNonNull(task, "task 不能为空");
        SubAgentRunner.RunOutcome outcome = runner.run(task);
        appendHistory(outcome.record());
        return outcome.result();
    }

    /**
     * 使用虚拟线程 + 信号量有界并发执行一批子任务，按原始输入顺序返回结果并隔离单任务失败。
     */
    public List<SubAgentResult> runParallel(List<SubAgentTask> tasks, Integer maxConcurrencyOverride) {
        if (tasks == null || tasks.isEmpty()) {
            throw new IllegalArgumentException("tasks 不能为空");
        }
        if (tasks.size() > MAX_TASKS_PER_BATCH) {
            throw new IllegalArgumentException("单次并发任务数不能超过 " + MAX_TASKS_PER_BATCH + " 个");
        }
        int effectiveConcurrency = maxConcurrencyOverride == null
                ? this.maxConcurrency
                : clampConcurrency(maxConcurrencyOverride);

        Semaphore semaphore = new Semaphore(effectiveConcurrency);
        List<Future<SubAgentResult>> futures = new ArrayList<>(tasks.size());

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (SubAgentTask task : tasks) {
                futures.add(executor.submit(() -> executeBounded(task, semaphore)));
            }
            List<SubAgentResult> orderedResults = new ArrayList<>(tasks.size());
            for (int i = 0; i < tasks.size(); i++) {
                SubAgentTask task = tasks.get(i);
                try {
                    orderedResults.add(futures.get(i).get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    SubAgentResult interrupted = new SubAgentResult(
                            task.id(), task.role(), false, "", "等待子任务结果被中断", Usage.ZERO, 0);
                    appendFailureRecord(task, interrupted.error());
                    orderedResults.add(interrupted);
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    String message = cause == null ? e.getMessage()
                            : (cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage());
                    SubAgentResult failed = new SubAgentResult(
                            task.id(), task.role(), false, "", message, Usage.ZERO, 0);
                    appendFailureRecord(task, message);
                    orderedResults.add(failed);
                }
            }
            return List.copyOf(orderedResults);
        }
    }

    private SubAgentResult executeBounded(SubAgentTask task, Semaphore semaphore) {
        boolean acquired = false;
        try {
            semaphore.acquire();
            acquired = true;
            SubAgentRunner.RunOutcome outcome = runner.run(task);
            appendHistory(outcome.record());
            return outcome.result();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            String msg = "子任务等待并发许可时被中断";
            appendFailureRecord(task, msg);
            return new SubAgentResult(task.id(), task.role(), false, "", msg, Usage.ZERO, 0);
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            appendFailureRecord(task, msg);
            return new SubAgentResult(task.id(), task.role(), false, "", msg, Usage.ZERO, 0);
        } finally {
            if (acquired) {
                semaphore.release();
            }
        }
    }

    public List<TaskRecord> recentTasks() {
        return recentTasks(historySize);
    }

    public List<TaskRecord> recentTasks(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        synchronized (history) {
            int size = history.size();
            if (size == 0) {
                return List.of();
            }
            int skip = Math.max(0, size - limit);
            List<TaskRecord> slice = new ArrayList<>(size - skip);
            int idx = 0;
            for (TaskRecord record : history) {
                if (idx++ >= skip) {
                    slice.add(record);
                }
            }
            return List.copyOf(slice);
        }
    }

    public String formatHistory(int limit) {
        List<TaskRecord> records = recentTasks(limit);
        if (records.isEmpty()) {
            return "暂无子代理任务执行记录（默认最大并发=" + maxConcurrency + "）。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("近期子代理任务记录（").append(records.size()).append(" 条，默认最大并发=").append(maxConcurrency).append("）：");
        for (TaskRecord record : records) {
            sb.append("\n  ").append(record.format());
        }
        return sb.toString();
    }

    private void appendHistory(TaskRecord record) {
        synchronized (history) {
            if (history.size() >= historySize) {
                history.pollFirst();
            }
            history.addLast(record);
        }
    }

    private void appendFailureRecord(SubAgentTask task, String error) {
        String now = Instant.now().toString();
        appendHistory(new TaskRecord(
                task.id(), task.role(), task.task(), task.allowWrite(),
                false, "", error, Usage.ZERO, 0, now, now));
    }

    public static int clampConcurrency(int requested) {
        if (requested <= 0) {
            return DEFAULT_MAX_CONCURRENCY;
        }
        return Math.min(requested, MAX_ALLOWED_CONCURRENCY);
    }
}
