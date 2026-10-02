package demo.demo05.gateway.auth;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public class CredentialVerifier {
    private static final String SECRET_ENV = "GATEWAY_CREDENTIAL_SECRET";

    public Mono<String> verify(String credential) {
        return Mono.fromCallable(() -> {
            if (!credential.startsWith("Bearer ")) {
                throw new SecurityException("非法凭证！");
            }
            return credential;
        });
    }
}
