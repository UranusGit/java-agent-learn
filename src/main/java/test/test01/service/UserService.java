package test.test01.service;

import org.springframework.security.core.userdetails.ReactiveUserDetailsService;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
public class UserService implements ReactiveUserDetailsService {
    @Override
    public Mono<UserDetails> findByUsername(String username) {
        System.out.printf("username %s pass %s%n", username, "test");
        return Mono.fromCallable(() -> User.builder()
                .username(username)
                .password("{noop}test")
                .authorities("admin")
                .build());
    }
}
