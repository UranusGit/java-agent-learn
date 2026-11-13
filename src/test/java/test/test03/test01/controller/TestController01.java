package test.test03.test01.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 电商详情页 BFF 聚合——`zip` 省下的时间不是优化出来的，是不浪费出来的
 */
@RestController
@RequestMapping("/test01")
public class TestController01 {
    private Mono<String> price(String id) {
        return Mono.delay(Duration.ofSeconds(10))
                .map(i -> "99.00");
    }

    private Mono<String> review(String id) {
        return Mono.delay(Duration.ofSeconds(15))
                .map(i -> "评论：一星好评！");
    }

    @GetMapping("/{id}")
    public Mono<String> product(@PathVariable("id") String id) {
        return Mono.zip(price(id), review(id))
                .map(t -> t.getT1() + " | " + t.getT2());
    }
}
