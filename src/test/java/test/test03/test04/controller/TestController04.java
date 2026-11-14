package test.test03.test04.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * 监控大屏·当前状态值——大屏任何时候挂上，立刻显示"现在"**
 */
@RestController
@RequestMapping("/test04")
public class TestController04 {
    private final Sinks.Many<String> status = Sinks.many().replay().latestOrDefault("状态：系统初始化");

    @GetMapping("/update/{state}")
    public Mono<String> update(@PathVariable String state) {
        status.tryEmitNext("状态：" + state);
        return Mono.just("已经更新：" + state);
    }

    @GetMapping("/live")
    public Flux<String> live() {
        return status.asFlux();
    }
}
