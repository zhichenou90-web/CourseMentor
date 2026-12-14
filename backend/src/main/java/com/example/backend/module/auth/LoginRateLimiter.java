package com.example.backend.module.auth;

import com.example.backend.config.AppProperties;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于滑动时间窗的密码登录限流器，同时按规范化账号名与来源地址维度限制高频试探。
 */
@Component
public class LoginRateLimiter {
    private static final int CLEANUP_INTERVAL = 128;

    private final AppProperties properties;
    private final Clock clock;
    private final Map<String, Deque<Instant>> accountFailures = new ConcurrentHashMap<>();
    private final Map<String, Deque<Instant>> ipFailures = new ConcurrentHashMap<>();
    private final AtomicInteger opsCount = new AtomicInteger();

    /** 使用系统 UTC 时钟与运行配置构造登录限流器。 */
    @org.springframework.beans.factory.annotation.Autowired
    public LoginRateLimiter(AppProperties properties) {
        this(properties, Clock.systemUTC());
    }

    /** 构造带可替换时钟的登录限流器，供单元测试精确验证时间窗过期行为。 */
    public LoginRateLimiter(AppProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /** 检查账号或来源地址是否已触发限流；触发时返回建议客户端重试等待秒数。 */
    public OptionalLong checkBlockedRetryAfterSeconds(String loginName, String remoteAddr) {
        var cfg = properties.getRateLimit();
        int windowSeconds = Math.max(10, cfg.getLoginWindowSeconds());
        Instant now = clock.instant();
        Instant cutoff = now.minusSeconds(windowSeconds);

        long retryAccount = computeRetryAfter(
                accountFailures.get(normalizeAccountKey(loginName)),
                cfg.getLoginAccountMaxAttempts(),
                cutoff,
                now,
                windowSeconds
        );
        long retryIp = computeRetryAfter(
                ipFailures.get(normalizeIpKey(remoteAddr)),
                cfg.getLoginIpMaxAttempts(),
                cutoff,
                now,
                windowSeconds
        );
        long maxRetry = Math.max(retryAccount, retryIp);
        return maxRetry > 0 ? OptionalLong.of(maxRetry) : OptionalLong.empty();
    }

    /** 在账号密码校验失败或账号停用时记录账号及来源地址两个维度的失败时间戳。 */
    public void recordFailure(String loginName, String remoteAddr) {
        var cfg = properties.getRateLimit();
        int windowSeconds = Math.max(10, cfg.getLoginWindowSeconds());
        Instant now = clock.instant();
        Instant cutoff = now.minusSeconds(windowSeconds);

        String accountKey = normalizeAccountKey(loginName);
        if (!accountKey.isEmpty()) {
            recordInBucket(accountFailures, accountKey, now, cutoff);
        }
        String ipKey = normalizeIpKey(remoteAddr);
        if (!ipKey.isEmpty()) {
            recordInBucket(ipFailures, ipKey, now, cutoff);
        }
        if (opsCount.incrementAndGet() % CLEANUP_INTERVAL == 0) {
            pruneStaleBuckets(accountFailures, cutoff);
            pruneStaleBuckets(ipFailures, cutoff);
        }
    }

    /** 在密码登录成功后清空该账号维度的失败计数（保留来源地址计数以防撞库）。 */
    public void recordSuccess(String loginName) {
        String key = normalizeAccountKey(loginName);
        if (!key.isEmpty()) {
            accountFailures.remove(key);
        }
    }

    /** 清空全部内存限流桶，供自动化测试隔离用例状态。 */
    public void reset() {
        accountFailures.clear();
        ipFailures.clear();
    }

    /** 将失败时间戳写入指定限流桶并顺带淘汰过期记录。 */
    private static void recordInBucket(Map<String, Deque<Instant>> store, String key, Instant now, Instant cutoff) {
        Deque<Instant> bucket = store.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (bucket) {
            evictExpired(bucket, cutoff);
            bucket.addLast(now);
        }
    }

    /** 计算指定桶是否超出最大允许失败次数，并推导距最早过期记录释放的秒数。 */
    private static long computeRetryAfter(
            Deque<Instant> bucket, int maxAttempts, Instant cutoff, Instant now, int windowSeconds
    ) {
        if (bucket == null || maxAttempts <= 0) {
            return 0L;
        }
        synchronized (bucket) {
            evictExpired(bucket, cutoff);
            if (bucket.size() < maxAttempts) {
                return 0L;
            }
            Instant oldest = bucket.peekFirst();
            if (oldest == null) {
                return 0L;
            }
            long waitSec = oldest.plusSeconds(windowSeconds).getEpochSecond() - now.getEpochSecond();
            return Math.max(1L, waitSec);
        }
    }

    /** 移除窗口截止时间之前的过期时间点。 */
    private static void evictExpired(Deque<Instant> bucket, Instant cutoff) {
        while (!bucket.isEmpty() && !bucket.peekFirst().isAfter(cutoff)) {
            bucket.pollFirst();
        }
    }

    /** 定期清理已经完全过期的空限流桶，控制内存占用。 */
    private static void pruneStaleBuckets(Map<String, Deque<Instant>> store, Instant cutoff) {
        store.entrySet().removeIf(entry -> {
            Deque<Instant> bucket = entry.getValue();
            synchronized (bucket) {
                evictExpired(bucket, cutoff);
                return bucket.isEmpty();
            }
        });
    }

    /** 统一规范化登录账号名作为限流键。 */
    private static String normalizeAccountKey(String loginName) {
        return loginName == null ? "" : loginName.strip().toLowerCase(Locale.ROOT);
    }

    /** 统一规范化客户端地址作为限流键。 */
    private static String normalizeIpKey(String remoteAddr) {
        return remoteAddr == null ? "" : remoteAddr.strip();
    }
}
