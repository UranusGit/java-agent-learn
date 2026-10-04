package demo.demo05.gateway.common.filters;

import demo.demo05.gateway.auth.CredentialVerifier;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

@Component
public class CredentialFilter implements WebFilter {
    private final CredentialVerifier verifier;

    public CredentialFilter(CredentialVerifier verifier) {
        this.verifier = verifier;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith("/demo05/gateway/chat")) {
            return chain.filter(exchange);
        }

        String authorization = exchange.getRequest().getHeaders()
                .getFirst(HttpHeaders.AUTHORIZATION);

        return verifier.verify(authorization)
                .flatMap(line -> {
                    exchange.getAttributes().put("assistantLine", line);
                    return chain.filter(exchange);
                })
                .onErrorResume(SecurityException.class, e -> unauthorized(exchange, e));
    }

    /**
     * 验签失败 → 401 + GatewayError JSON，不再往下走。
     */
    private Mono<Void> unauthorized(ServerWebExchange exchange, SecurityException e) {
        exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);

        byte[] bytes = ("{\"error\":\"" + e.getMessage() + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(bytes);
        return exchange.getResponse().writeWith(Mono.just(buffer));
    }
}
