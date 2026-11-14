package test.test03.test06.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.TimeUnit;

/**
 * 同一个阻塞调用，专用池 vs 全局池的线程归属对照
 */
@RestController
@RequestMapping("/test01")
public class TestController01 {
    private final Scheduler vendorAScheduler;

    public TestController01(Scheduler vendorAScheduler) {
        this.vendorAScheduler = vendorAScheduler;
    }

    private String sleep() {
        try {
            TimeUnit.SECONDS.sleep(1);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        return "供应商结果";
    }

    /**
     * 专用池版：阻塞跑在 vendor-a-worker-* 上——与其他阻塞任务物理隔离
     */
    @GetMapping("/dedicated")
    public Mono<String> dedicated() {
        return Mono.fromCallable(this::sleep)
                .subscribeOn(vendorAScheduler)
                .map(r -> r + "（执行线程 " + Thread.currentThread().getName() + "）");
    }

    /**
     * 全局池版（对照）：阻塞跑在全局 boundedElastic-* 上——与全服务共享
     */
    @GetMapping("/global")
    public Mono<String> global() {
        return Mono.fromCallable(this::sleep)
                .subscribeOn(Schedulers.boundedElastic())
                .map(r -> r + "（执行线程 " + Thread.currentThread().getName() + "）");
    }
}
