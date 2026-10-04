package test.test26.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.authorization.ReactiveAuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.server.authorization.AuthorizationContext;
import reactor.core.publisher.Mono;

@Slf4j
public class PremiumTokenManager implements ReactiveAuthorizationManager<AuthorizationContext> {
    private final String mock_token = "token";

    @Override
    public Mono<AuthorizationResult> authorize(Mono<Authentication> authentication, AuthorizationContext context) {
        log.info("开始获取token的值");
        String token = context.getExchange()
                .getRequest()
                .getHeaders()
                .getFirst("X-Auth-Token");

        log.info("开始比较");
        boolean isPass = mock_token.equals(token);

        log.info("封装权限判断的结果");
        return Mono.just(new AuthorizationDecision(isPass));
    }
}
