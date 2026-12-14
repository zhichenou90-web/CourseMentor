package com.example.backend.common.web;

import com.example.backend.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 为 AI 问答与学习计划生成提供用户级频率配额控制及全局最大并发上限信号量保护。
 */
@Component
public class AiTrafficGuard {
    private static final int CLEANUP_INTERVAL = 128;

    private final AppProperties properties;
    private final Clock clock;
    private final Map<Long, Deque<Instant>> userRequests = new ConcurrentHashMap<>();
    private final AtomicInteger opsCount = new AtomicInteger();
    private final Semaphore concurrencySemaphore;

    /** 使用默认系统时钟与配置文件上限初始化 AI 流量防护器。 */
    @org.springframework.beans.factory.annotation.Autowired
    public AiTrafficGuard(AppProperties properties) {
        this(properties, Clock.systemUTC());
    }

    /** 构造带可替换时钟的流量防护器，供单元测试验证时间窗与并发降级。 */
    public AiTrafficGuard(AppProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
        int maxConcurrent = Math.max(1, properties.getRateLimit().getAiMaxConcurrent());
        this.concurrencySemaphore = new Semaphore(maxConcurrent, true);
    }

    /**
     * 在发起上游 AI 调用前申请全局并发许可并校验当前用户滑动时间窗配额；
     * 调用方须在 try-with-resources 中及时释放许可。
     */
    public Permit acquire(long userId) {
        if (!concurrencySemaphore.tryAcquire()) {
            throw new AiRateLimitException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_OVERLOADED",
                    "AI 服务当前繁忙",
                    "当前同时咨询人数较多，AI 服务正在排队降载，请稍后再试。",
                    3L
            );
        }
        boolean quotaOk = false;
        try {
            checkAndRecordUserQuota(userId);
            quotaOk = true;
            return new Permit(concurrencySemaphore);
        } finally {
            if (!quotaOk) {
                concurrencySemaphore.release();
            }
        }
    }

    /** 清空所有用户频率计数窗口（仅用于测试隔离）。 */
    public void resetQuotas() {
        userRequests.clear();
    }

    /** 校验并记录单用户在当前滑动时间窗口内的 AI 调用次数。 */
    private void checkAndRecordUserQuota(long userId) {
        var cfg = properties.getRateLimit();
        int maxRequests = Math.max(1, cfg.getAiUserMaxRequests());
        int windowSeconds = Math.max(10, cfg.getAiUserWindowSeconds());
        Instant now = clock.instant();
        Instant cutoff = now.minusSeconds(windowSeconds);

        Deque<Instant> bucket = userRequests.computeIfAbsent(userId, k -> new ArrayDeque<>());
        synchronized (bucket) {
            evictExpired(bucket, cutoff);
            if (bucket.size() >= maxRequests) {
                Instant oldest = bucket.peekFirst();
                long waitSec = oldest == null ? 5L
                        : Math.max(1L, oldest.plusSeconds(windowSeconds).getEpochSecond() - now.getEpochSecond());
                throw new AiRateLimitException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "AI_RATE_LIMITED",
                        "AI 请求过于频繁",
                        "您的 AI 请求过于频繁，请在 " + waitSec + " 秒后再试。",
                        waitSec
                );
            }
            bucket.addLast(now);
        }

        if (opsCount.incrementAndGet() % CLEANUP_INTERVAL == 0) {
            userRequests.entrySet().removeIf(entry -> {
                Deque<Instant> q = entry.getValue();
                synchronized (q) {
                    evictExpired(q, cutoff);
                    return q.isEmpty();
                }
            });
        }
    }

    /** 清除过期的时间戳条目。 */
    private static void evictExpired(Deque<Instant> bucket, Instant cutoff) {
        while (!bucket.isEmpty() && !bucket.peekFirst().isAfter(cutoff)) {
            bucket.pollFirst();
        }
    }

    /** 表示一次已获取的全局 AI 并发执行许可，支持幂等释放。 */
    public static final class Permit implements AutoCloseable {
        private final Semaphore semaphore;
        private final AtomicBoolean released = new AtomicBoolean(false);

        /** 包装底层信号量以便自动归还并发名额。 */
        private Permit(Semaphore semaphore) {
            this.semaphore = semaphore;
        }

        /** 幂等释放当前持有的并发许可。 */
        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                semaphore.release();
            }
        }
    }
}
