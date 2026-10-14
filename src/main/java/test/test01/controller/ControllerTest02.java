package test.test01.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import test.test01.service.TestService;

@RestController
@RequestMapping("/test01")
@Slf4j
public class ControllerTest02 {
    private final TestService service;

    public ControllerTest02(TestService service) {
        this.service = service;
    }

    @PreAuthorize("hasRole('admin')")
    @GetMapping("/test02")
    public Mono<String> test01(ServerWebExchange exchange) {
        log.info("正在执行Controller方法");
        String name = exchange.getAttribute("name");
        System.out.println(name);
        return service.test();
    }

    @PreAuthorize("hasRole('admin')")
    @GetMapping("/user02")
    public Mono<String> user01() {
        log.info("正在执行 User 方法");
        return service.test();
    }

    @PreAuthorize("hasRole('admin')")
    @GetMapping("/admin02")
    public Mono<String> admin01() {
        log.info("正在执行 Admin 方法");
        return service.test();
    }
}
