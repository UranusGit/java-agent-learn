package test.test01.auth;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public class AuthAuthentication {
    /**
     * 用户认证
     */
    public Mono<UserDto> authentication(String username, String password) {
        return switch (username) {
            case "zhangsan" -> Mono.just(new UserDto("zhangsan", "user"));
            case "lisi" -> Mono.just(new UserDto("lisi", "user"));
            case "admin" -> Mono.just(new UserDto("admin", "admin"));
            default -> throw new SecurityException("用户不存在");
        };
    }


    public record UserDto(String username, String role) {

    }
}
