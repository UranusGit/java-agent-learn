package test.test01.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.authorization.ReactiveAuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.server.authorization.AuthorizationContext;
import reactor.core.publisher.Mono;

@Slf4j
public class PremiumTokenManager implements ReactiveAuthorizationManager<AuthorizationContext> {
    @Override
    public Mono<AuthorizationResult> authorize(Mono<Authentication> authentication, AuthorizationContext context) {

        log.info("开始获取token的值");
        String token = context.getExchange()
                .getRequest()
                .getHeaders()
                .getFirst("X-Auth-Token");

        log.info("开始比较");
        TestJwtDecoder decoder = new TestJwtDecoder();

        log.info("封装权限判断的结果");
        return decoder.decode(token)
                .doOnError(error -> new SecurityException("认证已经过期"))
                .flatMap(v -> {
                    String role = v.getClaim("role");
                    System.out.println("role = " + role);
                    if (!"admin".equals(role)) {
                        throw new SecurityException("权限不足！");
                    }
                    return Mono.just(new AuthorizationDecision(true));
                });
    }
}
