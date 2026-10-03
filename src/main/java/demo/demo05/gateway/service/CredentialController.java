package demo.demo05.gateway.service;

import demo.demo05.gateway.auth.CredentialIssuer;
import demo.demo05.gateway.common.req.IssusReq;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/demo05/gateway")
public class CredentialController {
    private final CredentialIssuer issuer;

    public CredentialController(CredentialIssuer issuer) {
        this.issuer = issuer;
    }


    @PostMapping("/credential/issue")
    public Mono<ResponseEntity<String>> issue(@RequestBody IssusReq issusReq) {
        return Mono.just(ResponseEntity.ok(issuer.issue(issusReq.assistantLine(), issusReq.expiry())));
    }
}
