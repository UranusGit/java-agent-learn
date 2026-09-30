package demo.demo04.service;

import demo.demo04.content.KeyContent;
import demo.demo04.content.entity.UsageEntity;
import demo.demo04.content.utils.IdUtils;
import demo.demo04.content.utils.RedisUtils;
import demo.demo04.mapper.UsageMapper;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.Map;

@Service
public class QuotaService {
    private final RedisUtils redis;
    private final UsageMapper mapper;

    public QuotaService(RedisUtils redis, UsageMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    /**
     * 预检 度当日热计数，超限不放行
     * 没有键 = 今天没有用过，0，直接放行
     */
    public Mono<Boolean> check(String sessionId) {
        String quotaKey = KeyContent.getQuotaKey(sessionId);

        return redis.checkQuota(quotaKey);
    }

    public void record(String sessionId, String runId, Integer promptTokens, Integer completionTokens) {
        long p = promptTokens == null ? 0 : promptTokens;
        long c = completionTokens == null ? 0 : completionTokens;

        String key = KeyContent.getQuotaKey(sessionId);
        redis.increment(key, c);

        UsageEntity quota = new UsageEntity();
        quota.setId(IdUtils.createId());
        quota.setSessionId(sessionId);
        quota.setRunId(runId);
        quota.setPromptTokens((int) p);
        quota.setCompletionTokens((int) c);
        mapper.insert(quota);
    }

    public Mono<Map<String, Long>> quota(String sessionId) {
        String key = KeyContent.getQuotaKey(sessionId);
        return redis.getQuota(key);
    }
}
