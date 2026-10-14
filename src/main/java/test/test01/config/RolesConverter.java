package test.test01.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;

import java.util.List;

@Slf4j
public class RolesConverter implements Converter<Jwt, Mono<AbstractAuthenticationToken>> {
    @Override
    public Mono<AbstractAuthenticationToken> convert(Jwt jwt) {
        String role = jwt.getClaim("role");
        String username = jwt.getClaim("username");
        log.info("用户 {} 的角色为：{}", username, role);
        List<GrantedAuthority> authorities = StringUtils.hasLength(role) ? List.of(new SimpleGrantedAuthority("ROLE_" + role)) : List.of();
        return Mono.just(new JwtAuthenticationToken(jwt, authorities));
    }
}
