package demo.demo05.gateway.controller;

import demo.demo05.gateway.error.GatewayError;
import demo.demo05.gateway.service.LlmGatewayService;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo05/gateway")
public class LlmGatewayController {
    private final LlmGatewayService gateway;

    public LlmGatewayController(LlmGatewayService gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody Mono<String> body) {
        return gateway.proxy(authorization, body);
    }

    /**
     * 验签失败
     */
    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<GatewayError> unauthorized(SecurityException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new GatewayError(e.getMessage()));
    }
}
