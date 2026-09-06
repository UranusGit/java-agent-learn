package demo.demo05.gateway.auth;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 签发网关私有证书。业务进程内存中永远没有供应商 Key
 */
@Component
public class CredentialIssuer {
    private static final long TTL_MILLIS = 15 * 60 * 1000L;
    private final CredentialVerifier verifier;

    public CredentialIssuer(CredentialVerifier verifier) {
        this.verifier = verifier;
    }

    public Mono<Credential> issue(String businessLine, String longTermKey) {
        String adminKey = System.getenv("GATEWAY_ADMIN_KEY");
        if (adminKey == null || !MessageDigest.isEqual(longTermKey.getBytes(StandardCharsets.UTF_8), adminKey.getBytes(StandardCharsets.UTF_8))) {
            return Mono.error(new SecurityException("长期密钥错误"));
        }

        long expiresAt = System.currentTimeMillis() + TTL_MILLIS;
        String payload = businessLine + "." + expiresAt;
        return Mono.just(new Credential(payload + "." + verifier.sign(payload), expiresAt));
    }


    public record Credential(String value, long expiresAt) {

    }
}
