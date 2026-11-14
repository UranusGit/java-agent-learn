package test.test03.test06.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 报表服务·一段请求的线程旅程——三段各在各的池，眼见为实
 */
@RestController
@RequestMapping("/test03")
public class TestController03 {
    @GetMapping("/report")
    public Mono<String> report() {
        return Mono.fromCallable(() -> {
                    Thread.sleep(100);
                    return "原始数据X" + 1000;
                }).subscribeOn(Schedulers.boundedElastic())
                .publishOn(Schedulers.parallel())
                .map(raw -> {
                    long checkSum = 0;
                    for (int i = 0; i < 2000000; i++) {
                        checkSum += i;
                    }
                    return raw + "，校验和=" + checkSum + "（计算线程: "
                            + Thread.currentThread().getName() + "）";
                })
                .map(result -> result + "；查库线程，boundedElastic-*，计算线程前");
    }
}
