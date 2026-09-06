package demo.demo05.gateway.controller;

import demo.demo05.gateway.auth.CredentialIssuer;
import demo.demo05.gateway.error.GatewayError;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo05/gateway/credentials")
public class CredentialController {
    private final CredentialIssuer issuer;

    public CredentialController(CredentialIssuer issuer) {
        this.issuer = issuer;
    }

    public Mono<ResponseEntity<?>> issue(@RequestBody IssueRequest req) {
        return issuer.issue(req.businessLine(), req.longTermKey())
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .onErrorResume(SecurityException.class, e -> Mono.just(
                        ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                                .body(new GatewayError(e.getMessage()))
                ));
    }

    public record IssueRequest(String businessLine, String longTermKey) {

    }
}
