package test.test26.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {
    @Bean
    public SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http) {
        return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(Customizer.withDefaults())
                .authorizeExchange(ex -> ex // 整体来说前面是路径规则，后面是可以访问该路径的access的规则。需要注意一点：具体的规则在前面，宽泛的规则在后面
                        .pathMatchers("/test26/**").access(new PremiumTokenManager()) //满足上述条件需要符合access的校验规则
                        .anyExchange().authenticated() // 需要登录
                )
                .build();
    }
}
