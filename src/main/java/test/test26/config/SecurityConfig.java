package test.test26.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableReactiveMethodSecurity;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.web.server.SecurityWebFilterChain;

@Configuration
@EnableWebFluxSecurity
@EnableReactiveMethodSecurity // 如果使用方法级别注解，需要打开这个开关
public class SecurityConfig {
    @Bean
    public SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http, ReactiveJwtDecoder decoder) {
        return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                /* 声明我的资源服务器是通过Jwt进行校验的
                 * 这个地方做了三件事
                 * 1，在过滤器链里加一个环节：从请求的 `Authorization: Bearer xxx` 头里取出 token
                 * 2，调用decoder 进行解析
                 * 3，调用自定义的converter方法，进行转换
                 * */
                .oauth2ResourceServer(oauth -> oauth.jwt(
                        jwt -> jwt.jwtDecoder(decoder)
                                .jwtAuthenticationConverter(new RolesConverter())
                ))
                .authorizeExchange(ex -> ex // 整体来说前面是路径规则，后面是可以访问该路径的access的规则。需要注意一点：具体的规则在前面，宽泛的规则在后面
                        .pathMatchers("/test26/credential").permitAll()
                        .pathMatchers("/test26/test01", "/test26/admin01", "/test26/user01").hasAnyRole("user") //满足上述条件需要符合access的校验规则
                        .anyExchange().authenticated() // 需要登录
                )
                .build();
    }
}
