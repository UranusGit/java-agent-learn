package test.test01.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import test.test01.auth.AuthAuthentication;
import test.test01.auth.AuthIssuer;

@RestController
@RequestMapping("/test26/credential")
public class CredentialController {
    private final AuthIssuer issuer;
    private final AuthAuthentication authentication;

    public CredentialController(AuthIssuer issuer, AuthAuthentication authentication) {
        this.issuer = issuer;
        this.authentication = authentication;
    }

    @GetMapping
    public Mono<String> getToken(String username, String password) {
        return authentication.authentication(username, password)
                .flatMap(user -> issuer.getToken(user.username(), user.role()));
    }
}
