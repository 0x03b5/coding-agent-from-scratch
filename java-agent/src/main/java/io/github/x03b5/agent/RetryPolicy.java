package io.github.x03b5.agent;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 模型 HTTP 请求的重试策略。仅用于网络故障和临时服务端错误，不掩盖参数或鉴权错误。
 *
 * @param maxRetries 最大重试次数（不含首次请求）；0 表示不重试，默认 5 次
 * @param initialDelay 首次重试的基础退避时长，后续按指数翻倍
 * @param maxDelay 单次退避上限，同时限制服务端 Retry-After 的最大等待时长
 */
public record RetryPolicy(int maxRetries, Duration initialDelay, Duration maxDelay) {
    /** 默认最多重试 5 次（连同首次共 6 次尝试），指数退避 500ms 起步、上限 16s。 */
    public static final RetryPolicy DEFAULT =
            new RetryPolicy(5, Duration.ofMillis(500), Duration.ofSeconds(16));

    /** 校验重试次数与退避时长范围。 */
    public RetryPolicy {
        if (maxRetries < 0) throw new IllegalArgumentException("maxRetries 不能为负数");
        Objects.requireNonNull(initialDelay, "initialDelay 不能为空");
        Objects.requireNonNull(maxDelay, "maxDelay 不能为空");
        if (initialDelay.isNegative() || maxDelay.isNegative()) {
            throw new IllegalArgumentException("退避时长不能为负数");
        }
        if (maxDelay.compareTo(initialDelay) < 0) {
            throw new IllegalArgumentException("maxDelay 不能小于 initialDelay");
        }
    }

    /**
     * 计算第 retry 次重试（从 1 开始）的等待时长。
     * 优先尊重服务端的 Retry-After，否则按指数退避并加入 0.75~1.0 随机抖动，避免并发同时重打上游。
     *
     * @param retry 当前重试序号（1..maxRetries）
     * @param retryAfter 服务端通过 Retry-After 返回的建议等待时长，无则传 null
     * @return 实际等待时长，不超过 maxDelay
     */
    Duration delayFor(int retry, Duration retryAfter) {
        if (maxDelay.isZero()) return Duration.ZERO;
        if (retryAfter != null && !retryAfter.isNegative()) {
            return retryAfter.compareTo(maxDelay) > 0 ? maxDelay : retryAfter;
        }
        if (initialDelay.isZero()) return Duration.ZERO;
        long baseMillis = initialDelay.toMillis();
        long maxMillis = maxDelay.toMillis();
        int shift = Math.min(Math.max(retry - 1, 0), 30);
        long exponential = shift >= 30 || baseMillis > (maxMillis >> shift)
                ? maxMillis : baseMillis << shift;
        double jitter = 0.75 + ThreadLocalRandom.current().nextDouble(0.25);
        return Duration.ofMillis(Math.max(1, Math.round(exponential * jitter)));
    }
}
