package test.test03.test04.controller;

import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * 投屏/移动端半路加入——replay 房补历史再接直播，bestEffort 房只看后续
 * 先调用开启直播，然后查看对应的直播房间
 */
@RestController
@RequestMapping("/test01")
public class TestController01 {
    private Map<String, Sinks.Many<String>> rooms = new HashMap<>();

    /**
     * 两个建房入口共用的开播逻辑：60 帧
     */
    private Mono<String> rooms(String id, Sinks.Many<String> sink) {
        rooms.put(id, sink);
        Flux.interval(Duration.ofSeconds(1))
                .take(60)
                .doOnNext(i -> sink.tryEmitNext("帧 " + (i + 1)))
                .doOnComplete(() -> {
                    sink.tryEmitComplete();
                    rooms.remove(id, sink);
                })
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();
        return Mono.just("完成 " + id);
    }

    /**
     * 开始回放,replay().limit(20)——半路加入者先补最近 20 帧再接直播
     */
    @GetMapping("/begin")
    public Mono<String> beginDelay(@RequestParam("id") String id) {
        return rooms(id, Sinks.many().replay().limit(20));
    }

    /**
     * 开 直播房.directBestEffort——加入前的帧收不到
     */
    @GetMapping("/live")
    public Mono<String> beginLive(@RequestParam("id") String id) {
        return rooms(id, Sinks.many().multicast().directBestEffort());
    }

    /**
     * 任意端看直播：拿到房间的订阅端，房已经散了的明确信号而不是一直空流悬挂
     */
    @GetMapping("/read/{id}")
    public Flux<String> read(@PathVariable String id) {
        Sinks.Many<String> room = rooms.get(id);
        return room != null ? room.asFlux() : Flux.just("【room ended】");
    }
}
