package test.test03.test01.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.TimeUnit;

/**
 * IoT 设备接入网关——让 EventLoop 只做 I/O，重活挪走
 */
@RestController
@RequestMapping("/test03")
public class TestController03 {
    private String load(User user) {
        try {
            TimeUnit.MILLISECONDS.sleep(300);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        return user.username() + " @ " + user.password();
    }

    @GetMapping("/chat")
    public Mono<String> chat() {
        // 重活挪到 parallel 池（CPU 密集专用）；EventLoop 只负责收请求、发响应
        return Mono.fromCallable(() -> load(new User("user01", "pass01")))
                .subscribeOn(Schedulers.parallel())
                .map(parsed -> "ask:" + parsed + "(处理线程 " + Thread.currentThread().getName() + " )");
    }


    private record User(String username, String password) {
    }
}
