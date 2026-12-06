package test.test15.chat.common.client;

import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import reactor.core.publisher.Mono;
import test.test15.chat.common.dto.QuotaDecision;

@HttpExchange
public interface PlatformClient {
    @GetExchange("/test15/tenant/quota/acquire")
    Mono<QuotaDecision> acquire(@RequestParam String tenantId);
}
