package test.test26.test;

import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@SpringBootTest
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Slf4j
public class Test02 {
    private final String secret = Base64.getEncoder().encodeToString(new byte[32]);

    @Test
    void test01() {
        String token = sign();
        System.out.println(token);
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withSecretKey(getKey())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        JwtTimestampValidator validator = new JwtTimestampValidator();
        validator.setAllowEmptyExpiryClaim(false); // 不允许过期，默认为true，改为false
        decoder.setJwtValidator(validator);

        try {
            decoder.decode(token).block();
            System.out.println("解析成功，开始休眠……");
            for (int i = 1; i < 200; i++) {
                TimeUnit.SECONDS.sleep(1);
                decoder.decode(token).block();
                System.out.println("第" + i + "秒 验证通过！");
            }
        } catch (Exception e) {
            log.error(e.getMessage());
        }
    }

    private SecretKeySpec getKey() {
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    private String sign() {
        NimbusJwtEncoder encoder = NimbusJwtEncoder.withSecretKey(getKey())
                .algorithm(MacAlgorithm.HS256)
                .build();

        JwtClaimsSet claimsSet = JwtClaimsSet.builder()
                .id(UUID.randomUUID().toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plus(Duration.ofSeconds(45)))
                .claims(map -> map.put("123123", "qewqweqwe"))
                .build();

        Jwt jwt = encoder.encode(JwtEncoderParameters.from(claimsSet));
        return jwt.getTokenValue();
    }
}
