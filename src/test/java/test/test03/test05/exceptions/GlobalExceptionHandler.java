package test.test03.test05.exceptions;


import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import reactor.core.publisher.Mono;
import test.test03.test05.controller.TestController04;

@RestControllerAdvice
public class GlobalExceptionHandler {
    @ExceptionHandler(TestController04.QuotaExceededException.class)
    public Mono<ResponseEntity<ProblemDetail>> quotaExceededExceptionHandler(TestController04.QuotaExceededException e) {
        return Mono.deferContextual(ctx -> {
            ProblemDetail body = ProblemDetail.forStatusAndDetail(
                    HttpStatus.TOO_MANY_REQUESTS, "本月配额已经耗尽"
            );
            body.setProperty("code", "QUOTA_EXCEEDED");
            body.setProperty("tenantId", ctx.getOrDefault("tenantId", "-"));
            return Mono.just(ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(body));
        });
    }
}
