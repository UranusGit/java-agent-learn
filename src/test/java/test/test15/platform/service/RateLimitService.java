package test.test15.platform.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import test.test15.platform.common.content.TenantProfileRateAlgo;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 限流三算法分发表
 */
@Service
@Slf4j
public class RateLimitService {
    private static final DateTimeFormatter MINUTE_FMT = DateTimeFormatter.ofPattern("yyyyMMddmm");
    private static final String TENANT_QUOTA = "test15:tenant:quota:%s:%s";
    private static final String TENANT_SLIDING = "test15:tenant:sliding:%s";
    private final ReactiveStringRedisTemplate redis;
    private final TenantProfileService profiles;

    public RateLimitService(ReactiveStringRedisTemplate redis, TenantProfileService profiles) {
        this.redis = redis;
        this.profiles = profiles;
    }

    public Mono<Boolean> tryAcquire(String tenantId) {
        return profiles.getProfile(tenantId)
                .switchIfEmpty(Mono.error(new IllegalStateException("租户未建档：" + tenantId)))
                .flatMap(profile -> {
                    int rpm = profile.getRpm();
                    String rateAlgo = profile.getRateAlgo();
                    return switch (TenantProfileRateAlgo.valueOf(rateAlgo)) {
                        case fixed -> tryFixed(tenantId, rpm);
                        case sliding -> trySliding(tenantId, rpm);
                    };
                });
    }

    /**
     * 固定窗口： String INCR + 首次补 TTL
     * 每分钟只要换窗口名就直接天然重置
     */
    private Mono<Boolean> tryFixed(String tenantId, int rpm) {
        String key = TENANT_QUOTA.formatted(tenantId, LocalDateTime.now().format(MINUTE_FMT));
        return redis.opsForValue().increment(key)
                .flatMap(count -> {
                    Mono<Boolean> ttl = count == 1 ? redis.expire(key, Duration.ofSeconds(120)) :
                            Mono.just(true);
                    return ttl.map(ignore -> {
                        boolean allowed = count <= rpm;
                        if (!allowed) {
                            log.info("【限流】{} 固定窗口拒绝：本窗口第 {} 次，上限 {}", tenantId, count, rpm);
                        }
                        return allowed;
                    });
                });
    }

    /**
     * 滑动窗口：ZSet 时间戳成员
     * 修理固定窗口的交界双倍的问题
     * 先数后加：只记录放行的数量，被拒绝的请求不进窗口，不占坑位
     */
    private Mono<Boolean> trySliding(String tenantId, int rpm) {
        String key = TENANT_SLIDING.formatted(tenantId);
        long now = System.currentTimeMillis();
        String member = now + "-" + UUID.randomUUID();
        // 每次都往 key 这个队列中加一对象，一分钟换一个队列。
        // 逻辑删除近一分钟以外的，然后获取这个队列的总数量，然后再判断整体校验逻辑
        return redis.opsForZSet().removeRangeByScore(key, Range.closed(0.0, (double) (now - 60_000)))
                .then(redis.opsForZSet().size(key))
                .flatMap(count -> {
                    if (count >= rpm) {
                        log.info("【限流】{} 固定窗口拒绝：近 60s 已有 {} 笔，上限 {}", tenantId, count, rpm);
                        return Mono.just(false);
                    }
                    return redis.opsForZSet().add(key, member, now)
                            .then(redis.expire(key, Duration.ofMinutes(5)))
                            .thenReturn(true);
                });
    }
}
