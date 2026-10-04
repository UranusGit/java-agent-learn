package test.test26.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import test.test26.service.TestService;

@RestController
@RequestMapping("/test26")
@Slf4j
public class ControllerTest01 {
    private final TestService service;

    public ControllerTest01(TestService service) {
        this.service = service;
    }

    @GetMapping("/test")
    public Mono<String> test(ServerWebExchange exchange) {
        log.info("正在执行Controller方法");
        String name = exchange.getAttribute("name");
        System.out.println(name);
        return service.test();
    }
}
