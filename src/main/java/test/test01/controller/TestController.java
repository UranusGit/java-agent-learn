package test.test01.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import test.test01.service.TestService;

@RestController
@RequestMapping("/test01")
public class TestController {
    private final TestService service;

    public TestController(TestService service) {
        this.service = service;
    }

    @PostMapping("/chat")
    public String chat(ServerWebExchange exchange) {
        System.out.println(exchange.getAttributes());
        System.out.println("Controller");
        return service.test01();
    }
}
