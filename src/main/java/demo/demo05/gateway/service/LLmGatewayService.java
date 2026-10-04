package demo.demo05.gateway.service;

import demo.demo05.gateway.auth.CredentialVerifier;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
public class LLmGatewayService {
    private static final String baseurl = "https://api.deepseek.com/chat/completions";
    private final WebClient client;
    private final CredentialVerifier verifier;

    public LLmGatewayService(WebClient.Builder builder, CredentialVerifier verifier) {
        this.client = builder
                .baseUrl(baseurl)
                .build();
        this.verifier = verifier;
    }

    public Mono<ResponseEntity<Flux<DataBuffer>>> proxy(String authorization, Mono<String> body) {
        return body.flatMap(requestBody -> verifier.verify(authorization)
                .flatMap(a -> {
                    Flux<DataBuffer> dataBuffer = client.post()
                            .headers(h -> {
                                if (a != null) {
                                    h.set("Authorization", "");
                                }
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(requestBody)
                            .retrieve()
                            .bodyToFlux(DataBuffer.class);

                    return Mono.just(ResponseEntity.ok()
                            .contentType(MediaType.TEXT_EVENT_STREAM)
                            .body(dataBuffer)
                    );
                }));
    }
}
