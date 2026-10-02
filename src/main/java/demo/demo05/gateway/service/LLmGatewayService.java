package demo.demo05.gateway.service;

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

    public LLmGatewayService(WebClient.Builder builder) {
        this.client = builder
                .baseUrl(baseurl)
                .build();
    }

    public Mono<ResponseEntity<Flux<DataBuffer>>> proxy(String authorization, Mono<String> body) {
        return body.flatMap(requestBody -> {
            Flux<DataBuffer> dataBuffer = client.post()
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
                    .body(dataBuffer)
            );
        });
    }
}
