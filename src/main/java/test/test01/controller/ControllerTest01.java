package test.test01.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import test.test01.service.TestService;

@RestController
@RequestMapping("/test26")
@Slf4j
public class ControllerTest01 {
    private final TestService service;

    public ControllerTest01(TestService service) {
        this.service = service;
    }

    @GetMapping("/test01")
    public Mono<String> test01(ServerWebExchange exchange) {
        log.info("正在执行Controller方法");
        String name = exchange.getAttribute("name");
        System.out.println(name);
        return service.test();
    }

    @GetMapping("/user01")
    public Mono<String> user01() {
        log.info("正在执行 User 方法");
        return service.test();
    }

    @GetMapping("/admin01")
    public Mono<String> admin01() {
        log.info("正在执行 Admin 方法");
        return service.test();
    }
}
