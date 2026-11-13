package test.test03.test01.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.time.Duration;

/**
 * 云控制台部署日志——`produces` 一个属性决定"流式"还是"攒一坨"
 */
@RestController
@RequestMapping("/test04")
public class TestController04 {
    @GetMapping("/chat")
    public Flux<String> chat() {
        return Flux.interval(Duration.ofSeconds(1))
                .take(100)
                .map(i -> "这是：" + i);
    }
}
