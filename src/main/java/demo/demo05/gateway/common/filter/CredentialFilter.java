package demo.demo05.gateway.common.filter;

import demo.demo05.gateway.service.CredentialService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Slf4j
public class CredentialFilter implements WebFilter {
    private final CredentialService credential;

    public CredentialFilter(CredentialService credential) {
        this.credential = credential;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        System.out.println("exchange.getRequest().getURI() = " + exchange.getRequest().getURI());
        if (!"/demo05/gateway/chat/completions".equals(exchange.getRequest().getPath().toString())) {
            return chain.filter(exchange);
        }
        exchange.getRequest().getHeaders().forEach((key, value) -> System.out.println(key + " : " + value));
        System.out.println("exchange.getAttributes() = " + exchange.getAttributes());
        String token = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);

        if (!StringUtils.hasLength(token)) {
            return Mono.error(new SecurityException("证书不存在"));
        }

        token = token.replace("Bearer ", "");

        return credential.verify(token)
                .onErrorResume(SecurityException.class, error -> Mono.error(new SecurityException("证书校验不通过")))
                .flatMap(jwt -> {
                    String robotId = jwt.getClaim("robotId");
                    String sessionId = jwt.getClaim("sessionId");
                    log.info(sessionId);
                    exchange.getAttributes().put("sessionId", robotId + ":" + sessionId);
                    return chain.filter(exchange);
                });
    }
}
