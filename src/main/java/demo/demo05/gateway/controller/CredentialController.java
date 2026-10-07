package demo.demo05.gateway.controller;

import demo.demo05.gateway.common.content.req.CreateCredentialReq;
import demo.demo05.gateway.service.CredentialService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;


@RestController
@RequestMapping("/demo05/gateway")
@Slf4j
public class CredentialController {
    private final CredentialService service;

    public CredentialController(CredentialService service) {
        this.service = service;
    }


    /**
     * 用于生成短期证书
     */
    @PostMapping("/credential")
    public Mono<ResponseEntity<String>> credential(@RequestBody CreateCredentialReq req) {
        return Mono.just(ResponseEntity.ok(service.getCredential(req.robotId(), req.sessionId(), req.expireTime())));
    }

    /**
     * 用户进行对话
     */
    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(@RequestAttribute("sessionId") String sessionId, @RequestBody String body) {
        return service.chat(sessionId, body);
    }
}
