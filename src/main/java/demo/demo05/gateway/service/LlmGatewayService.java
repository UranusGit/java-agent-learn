package demo.demo05.gateway.service;

import demo.demo05.gateway.auth.CredentialVerifier;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 网关核心业务
 * 验签/收口/计量/路由等功能，都在该 Service 处理
 */
@Service
public class LlmGatewayService {
    /**
     * 学习态固定上游（步骤 2）；步骤 7 由 ModelRouter 接管后删除。
     */
    private static final String UPSTREAM_CHAT = "https://api.deepseek.com/v1/chat/completions";

    private final WebClient webClient;
    private final CredentialVerifier credentialVerifier;

    public LlmGatewayService(WebClient.Builder builder, CredentialVerifier credentialVerifier) {
        this.webClient = builder.build();
        this.credentialVerifier = credentialVerifier;
    }

    public Mono<ResponseEntity<Flux<DataBuffer>>> proxy(String authorization, Mono<String> body) {
        String credential = authorization == null ? "" : authorization;
        return body.flatMap(requestBody ->
                credentialVerifier.verify(credential)
                        .flatMap(bizLine -> passthrough(requestBody, authorization))
        );
    }

    public Mono<ResponseEntity<Flux<DataBuffer>>> passthrough(String requestBody, String authorization) {
        Flux<DataBuffer> upstream = webClient.post()
                .uri(UPSTREAM_CHAT)
                .headers(h -> {
                    if (authorization != null) {
                        h.set("Authorization", authorization);
                    }
                })
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(requestBody)
                .retrieve()
                .bodyToFlux(DataBuffer.class);

        return Mono.just(ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(upstream));
    }
}
