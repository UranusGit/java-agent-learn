package test.test03.test02.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.time.Duration;

/**
 * 监控告警·值班大屏多源汇聚——merge 的交错语义看得见
 */
@RestController
@RequestMapping("/test03")
public class TestController03 {
    @GetMapping("/chat")
    public Flux<String> chat() {
        Flux<String> host = Flux.interval(Duration.ofMillis(800))
                .map(i -> "主机告警 # " + (i + 1));
        Flux<String> net = Flux.interval(Duration.ofMillis(1300))
                .map(i -> "网络告警 # " + (i + 1));
        Flux<String> app = Flux.interval(Duration.ofMillis(2100))
                .map(i -> "应用告警 # " + (i + 1));
        return Flux.merge(host, net, app)
                .take(8);
    }
}
