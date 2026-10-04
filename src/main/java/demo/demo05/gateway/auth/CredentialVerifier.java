package demo.demo05.gateway.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Component
public class CredentialVerifier {
    private final int DEFAULT_TIME = 15;
    @Value("${jwt.credential.secret}")
    private String secret;

    public Mono<Boolean> verify(String credential) {
        return Mono.fromCallable(() -> {

            if (!credential.startsWith("Bearer ")) {
                throw new SecurityException("非法凭证！");
            }

            String token = credential.replace("Bearer ", "");

            JwtTimestampValidator validator = new JwtTimestampValidator();
            validator.setAllowEmptyExpiryClaim(false);

            SecretKeySpec key = getKey();
            NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withSecretKey(key)
                    .macAlgorithm(MacAlgorithm.HS256)
                    .build();

            decoder.setJwtValidator(validator);
            return decoder.decode(token)
                    .doOnError(error -> new SecurityException("证书过期"))
                    .flatMap(jwt -> Mono.just(true))
                    .block();
        });
    }

    public Mono<String> sign(String line, long expiry) {
        return Mono.fromCallable(() -> {
            SecretKeySpec key = getKey();
            NimbusJwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key)
                    .algorithm(MacAlgorithm.HS256)
                    .build();

            Instant now = Instant.now();
            JwtClaimsSet claimsSet = JwtClaimsSet.builder()
                    .id(UUID.randomUUID().toString())
                    .issuedAt(now)
                    .expiresAt(now.plus(Duration.ofMinutes(Math.max(expiry, DEFAULT_TIME))))
                    .claims(map -> map.put("line", line))
                    .build();

            return encoder.encode(JwtEncoderParameters.from(claimsSet))
                    .getTokenValue();
        });
    }

    private SecretKeySpec getKey() {
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }
}
