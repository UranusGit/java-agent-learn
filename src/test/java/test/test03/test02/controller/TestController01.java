package test.test03.test02.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 金融风控·贷前审批并行查数——flatMap 三兄弟的差异跑一遍就懂
 */
@RestController
@RequestMapping("/test02")
public class TestController01 {
    private Mono<String> test01() {
        return Mono.delay(Duration.ofSeconds(1))
                .map(i -> "test01");
    }

    private Mono<String> test02() {
        return Mono.delay(Duration.ofSeconds(3))
                .map(i -> "test02");
    }

    private Mono<String> test03() {
        return Mono.delay(Duration.ofSeconds(2))
                .map(i -> "test03");
    }

    /**
     * flatMap 并行
     */
    @GetMapping("/flat")
    public Mono<String> flat() {
        return Flux.just(test01(), test02(), test03())
                .flatMap(m -> m)
                .collectList()
                .map(list -> "结果是：" + list);
    }

    /**
     * 单一线程
     */
    @GetMapping("/concat")
    public Mono<String> concat() {
        return Flux.just(test01(), test02(), test03())
                .concatMap(m -> m)
                .collectList()
                .map(list -> "结果是：" + list);
    }

    /**
     * 并行并且保序
     */
    @GetMapping("/sequential")
    public Mono<String> flatSequential() {
        return Flux.just(test01(), test02(), test03())
                .flatMapSequential(m -> m)
                .collectList()
                .map(list -> "结果是：" + list);
    }
}
