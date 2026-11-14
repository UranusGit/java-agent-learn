package test.test03.test05.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 任意深层端点读租户——不传参、不 ThreadLocal，Context 随流自带
 */
@RestController
@RequestMapping("/test01")
public class TestController01 {
    @GetMapping("/data")
    public Mono<String> data() {
        return Mono.deferContextual(ctx ->
                Mono.just("租户" + ctx.getOrDefault("tenantId", "guest") + " 的数据"));
    }
}
