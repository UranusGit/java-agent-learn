package test.test26.test;


import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

/**
 *   key ─────────┐
 *                      ├──→ encoder ──→ jwt (成品)
 *   claimsSet ─────┘
 *      (还没签)     (干什么)     (签完了)
 */
@SpringBootTest
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test01 {
    /**
     * 构造 SecretKeySpec
     */
    @Test
    void test01() {
        String secretText = "my-super-secret-key-32-bytes!!";   // 临时用，后面会改
        SecretKeySpec key = new SecretKeySpec(
                secretText.getBytes(StandardCharsets.UTF_8),   // 字符串 → 字节数组
                "HmacSHA256");                                  // 算法名，要和签名算法一致

        // ★ 别直接 println(key) —— 那打出来是对象哈希，看不出任何信息
        System.out.println("key 对象 = " + key);
        System.out.println("算法名 = " + key.getAlgorithm());
        System.out.println("密钥长度 = " + key.getEncoded().length + " 字节");
        System.out.println("密钥的 hex = " + HexFormat.of().formatHex(key.getEncoded()));
    }

    /**
     * 生成一个32为的密钥
     */
    @Test
    void test02() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String secret = Base64.getEncoder().encodeToString(bytes);
        System.out.println("生成成功，现在结果长度是：" + secret.length());
        System.out.println(secret);
    }

    /**
     * 生成要给 Claim 里面封装的是密钥信息
     */
    @Test
    void test03() {
        JwtClaimsSet claimsSet = JwtClaimsSet.builder()
                .id(UUID.randomUUID().toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plus(Duration.ofMinutes(15)))
                .claims(map -> map.put("123123", "sdfsdfsdf"))
                .build();
        System.out.println(claimsSet);
    }

    /**
     * 获取 jwt 的结果
     */
    @Test
    void test04() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String secret = Base64.getEncoder().encodeToString(bytes);

        // 密钥
        SecretKeySpec key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");

        // 盖章机，使用的密钥和算法
        NimbusJwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key)
                .algorithm(MacAlgorithm.HS256) // 算法和密钥要对上
                .build();

        // 载荷
        JwtClaimsSet claimsSet = JwtClaimsSet.builder()
                .id(UUID.randomUUID().toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plus(Duration.ofMinutes(15)))
                .claims(map -> map.put("123123", "sdfsdfsdf"))
                .build();

        // 盖章，把载荷交给盖章机，出来成品
        Jwt jwt = encoder.encode(JwtEncoderParameters.from(claimsSet));
        System.out.println(jwt.getTokenValue());
    }
}
