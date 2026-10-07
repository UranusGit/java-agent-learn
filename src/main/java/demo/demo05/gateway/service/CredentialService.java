package demo.demo05.gateway.service;

import demo.demo04.content.utils.IdUtils;
import demo.demo05.gateway.common.content.dto.ModelDto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@Service
public class CredentialService {
    private final SecretKeySpec key;

    private final WebClient client;

    private static final Map<String, ModelDto> map = new HashMap<>() {{
        put("deepseek-flash", new ModelDto("deepseek-flash", "https://api.deepseek.com/chat/completions", "sk-9b8dad5dd00e4389a2f7e7fe11992041"));
    }};

    public CredentialService(@Value("${jwt.credential.secret}") String secret, WebClient.Builder builder) {
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.client = builder.build();
    }

    /**
     * 获取短期证书
     */
    public String getCredential(String robotId, String sessionId, int expireTime) {
        NimbusJwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key)
                .algorithm(MacAlgorithm.HS256)
                .build();
        Instant now = Instant.now();
        JwtClaimsSet claim = JwtClaimsSet.builder()
                .id(IdUtils.createId())
                .issuedAt(now)
                .expiresAt(now.plus(Duration.ofMinutes(expireTime)))
                .claims(map -> map.putAll(Map.of("robotId", robotId, "sessionId", sessionId)))
                .build();
        return encoder.encode(JwtEncoderParameters.from(claim)).getTokenValue();
    }

    /**
     * 短期证书校验
     */
    public Mono<Jwt> verify(String token) {
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        JwtTimestampValidator validator = new JwtTimestampValidator();
        validator.setAllowEmptyExpiryClaim(false);
        decoder.setJwtValidator(validator);

        return decoder.decode(token);
    }

    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(String sessionId, String body) {
        ModelDto model = map.get("deepseek-flash");

        return client.post()
                .uri(model.url())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + model.apiKey())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .toEntityFlux(DataBuffer.class);
    }
}
