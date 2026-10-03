package demo.demo05.gateway.auth;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class CredentialIssuer {
    private static final long ADD_TIME = 24 * 60 * 60 * 1000;
    private final CredentialVerifier verifier;

    public CredentialIssuer(CredentialVerifier verifier) {
        this.verifier = verifier;
    }

    public static void main(String[] args) {
        CredentialVerifier v = new CredentialVerifier();
        String line = "travel";
        String secret = "dev-secret-2026" + "." + line + "." + (System.currentTimeMillis() + ADD_TIME);
        String sign = v.sign(secret);
        log.info(sign);
        String block = v.verify("Bearer %s".formatted(sign)).block();
        log.info(block);
    }

    public String issue(String line, long expiry) {
        return null;
    }


}
