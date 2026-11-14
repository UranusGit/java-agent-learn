package test.test03.test05.filter;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

@Component
@Order(-100)
public class TenantContextFilter implements WebFilter {
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String tenantId = exchange.getRequest().getHeaders()
                .getFirst("X-Tenant-Id");
        if (tenantId == null) {
            tenantId = "guest";
        }
        return chain.filter(exchange)
                .contextWrite(Context.of("tenantId", tenantId));
    }
}
