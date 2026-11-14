package test.test03.test04.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 第三方 SDK 接入·回调桥接——命令式 onMessage 变响应式流**
 */
@RestController
@RequestMapping("/test02")
public class TestController02 {
    /**
     * 使用 multicast 可以进行多次监听
     */
    private final Sinks.Many<String> bridge = Sinks.many().multicast().onBackpressureBuffer();
    private final AtomicReference<Consumer<String>> listener = new AtomicReference<>(msg -> {
    });

    public TestController02() {
        listener.set(msg -> bridge.emitNext(msg, Sinks.EmitFailureHandler.FAIL_FAST));
    }

    /**
     * 监听所有的事项
     */
    @GetMapping("/events")
    public Flux<String> events() {
        return bridge.asFlux();
    }

    /**
     * 生产端，模拟收到外部消息
     */
    @GetMapping("/fire/{msg}")
    public Mono<String> fire(@PathVariable String msg) {
        listener.get().accept("SDK消息[" + msg + "]@" + System.currentTimeMillis());
        return Mono.just("已回调： " + msg);
    }
}
