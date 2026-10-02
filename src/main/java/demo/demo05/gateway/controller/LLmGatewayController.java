package demo.demo05.gateway.controller;

import demo.demo05.gateway.service.LLmGatewayService;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo05/gateway")
public class LLmGatewayController {
    private final LLmGatewayService gateway;

    public LLmGatewayController(LLmGatewayService gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/chat/complation")
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody Mono<String> body
    ) {
        // 薄壳纪律：验签/转发/计量 全在service完成，这个地方只做转发
        return gateway.proxy(authorization, body);
    }
}
