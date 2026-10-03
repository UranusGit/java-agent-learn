package demo.demo05.gateway.auth;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

@Component
public class CredentialVerifier {
    private static final String SECRET_ENV = "GATEWAY_CREDENTIAL_SECRET";

    public Mono<String> verify(String credential) {
        return Mono.fromCallable(() -> {
            String[] parts = credential.replaceFirst("(?i)^Bearer ", "").split("\\.");
            if (parts.length != 3) {
                throw new SecurityException("非法凭证！");
            }
            String payload = parts[0] + "." + parts[1];
            long expiry = Long.parseLong(parts[1]);

            byte[] expected = signBytes(payload);
            if (!MessageDigest.isEqual(expected, parts[2].getBytes(StandardCharsets.UTF_8))) {
                throw new SecurityException("凭证校验失败！");
            }
            if (System.currentTimeMillis() > expiry) {
                throw new SecurityException("凭证已过期！");
            }
            return parts[0];
        });
    }

    public String sign(String payload) {
        return HexFormat.of().formatHex(signBytes(payload));
    }

    private byte[] signBytes(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    System.getenv(SECRET_ENV).getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"
            ));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalArgumentException("参数错误，HMAC初始化失败：", e);
        }
    }
}
