package demo.demo05.gateway.controller;

import demo.demo05.gateway.auth.CredentialVerifier;
import demo.demo05.gateway.common.req.CredentialReq;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo05/credential")
public class CredentialController {
    private final CredentialVerifier verifier;

    public CredentialController(CredentialVerifier verifier) {
        this.verifier = verifier;
    }

    @PostMapping
    public Mono<String> credential(@RequestBody CredentialReq req) {
        return verifier.sign(req.line(), req.expiry());
    }
}
