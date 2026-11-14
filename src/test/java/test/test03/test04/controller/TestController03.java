package test.test03.test04.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * 发布系统/长任务·远程单值指令——Sinks.One 做"等着收"的长轮询
 */
@RestController
@RequestMapping("/test03")
public class TestController03 {
    private volatile Sinks.One<String> pending = Sinks.one();

    /**
     * 等待端：挂着等待指令到达，到达之后监听停止
     */
    @GetMapping("/wait")
    public Flux<String> waitCommand() {
        return pending.asMono()
                .flatMapMany(cmd -> Flux.just("收到指令：" + cmd));
    }

    /**
     * 发令端：发出指令并唤醒等待方。再换一个新的 Sinks.one 等下一轮
     *
     * @param cmd
     * @return
     */
    @GetMapping("/send/{cmd}")
    public Mono<String> send(@PathVariable String cmd) {
        Sinks.One<String> current = pending;
        current.emitValue(cmd, Sinks.EmitFailureHandler.FAIL_FAST);
        pending = Sinks.one();
        return Mono.just("已发出：" + cmd);
    }
}
