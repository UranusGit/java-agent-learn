package test.test03.test06.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.RejectedExecutionException;

/**
 * 电商大促·过载快速失败——排队上限让雪崩变成明确拒绝
 */
@RestController
@RequestMapping("/test04")
public class TestController04 {
    @GetMapping("/task")
    public Mono<String> task() {
        return Mono.fromCallable(() -> {
                    Thread.sleep(500);
                    return "任务完成";
                })
                .subscribeOn(Schedulers.newBoundedElastic(1, 2, "tiny-pool", 60, true))
                .onErrorResume(RejectedExecutionException.class, e -> Mono.just("排队已经满了，请稍后重试"));
    }
}
