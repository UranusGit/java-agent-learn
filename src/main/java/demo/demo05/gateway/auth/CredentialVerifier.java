package demo.demo05.gateway.auth;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 短期凭证验签
 */
@Component
public class CredentialVerifier {
    private static final String SECRET_ENV = "GATEWAY_CREDENTIAL_SECRET";

    public Mono<String> verify(String credential) {
        return Mono.fromCallable(() -> {
            String[] parts = credential.replaceFirst("(?i)^Bearer ", "").split("\\.");
            if (parts.length != 3) {
                throw new SecurityException("非法凭证格式");
            }
            String payload = parts[0] + "." + parts[1];
            long expiry = Long.parseLong(parts[1]);
            byte[] expected = signBytes(payload);
            // 常量时间比较防时序攻击。过期判断在眼前之后（先确认未篡改，再看时间）
            if (!MessageDigest.isEqual(expected, parts[2].getBytes(StandardCharsets.UTF_8))) {
                throw new SecurityException("凭证签名校验失败");
            }
            if (System.currentTimeMillis() > expiry) {
                throw new SecurityException("凭证已过期");
            }
            return parts[0];  // businessLine 从凭证还原，不可自报
        });
    }

    /**
     * 供 CredentialIssuer 复用签名逻辑。
     */
    public String sign(String payload) {
        return HexFormat.of().formatHex(signBytes(payload));
    }

    private byte[] signBytes(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    System.getenv(SECRET_ENV).getBytes(StandardCharsets.UTF_8), "HmacSHA256"
            ));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 初始化失败", e);
        }
    }
}
