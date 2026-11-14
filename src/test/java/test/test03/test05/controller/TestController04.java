package test.test03.test05.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 对外 API——业务校验失败抛领域异常，出口统一在 GlobalErrorHandler
 */
@RestController
@RequestMapping("/test04")
public class TestController04 {
    @GetMapping("/pay")
    public Mono<String> pay() {
        return Mono.error(new QuotaExceededException("本月额度已经超过配额"));
    }

    public static class QuotaExceededException extends RuntimeException {
        QuotaExceededException(String message) {
            super(message);
        }
    }
}
