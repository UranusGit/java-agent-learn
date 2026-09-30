package demo.demo04.controller;

import demo.demo04.content.dto.Result;
import demo.demo04.service.QuotaService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@RequestMapping("/demo05/quota")
public class QuotaController {
    private final QuotaService service;

    public QuotaController(QuotaService service) {
        this.service = service;
    }

    @GetMapping
    public Mono<Result<Map<String, Long>>> getQuota(@RequestParam("sessionId") String sessionId) {
        return service.quota(sessionId).map(Result::success);
    }
}
