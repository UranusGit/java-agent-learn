package test.test01.auth;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Component
public class AuthIssuer {
    private final String secret = "testsetsetsetsetsetsetsetsetsetset";

    public Mono<String> getToken(String username, String role) {
        return Mono.fromCallable(() -> {
            SecretKeySpec key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            NimbusJwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key)
                    .algorithm(MacAlgorithm.HS256)
                    .build();
            Instant now = Instant.now();
            JwtClaimsSet claimsSet = JwtClaimsSet.builder()
                    .id(UUID.randomUUID().toString())
                    .issuedAt(now)
                    .expiresAt(now.plus(Duration.ofDays(1)))
                    .claims(map -> map.putAll(Map.of("username", username, "role", role)))
                    .build();

            return encoder.encode(JwtEncoderParameters.from(claimsSet))
                    .getTokenValue();
        });
    }
}
