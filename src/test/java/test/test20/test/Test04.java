package test.test20.test;


import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import test.test20.utils.SleepUtils;

@SpringBootTest
@ActiveProfiles("test20")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Slf4j
public class Test04 {
    // 频道名收口在常量：发布端引用同一个常量——写错一个字符 = 广播静默失效，编译期查不出来
    private static final String CHANNEL = "test20:chan:config";
    private final ReactiveStringRedisTemplate redis;

    public Test04(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 订阅+发布
     */
    @Test
    void test01() {
        redis.listenToChannel(CHANNEL)
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(message -> log.info("实例1 {}", message))
                .doOnError(error -> log.error(error.getMessage()))
                .subscribe();

        redis.listenToChannel(CHANNEL)
                .map(ReactiveSubscription.Message::getMessage)
                .doOnNext(message -> log.info("实例2 {}", message))
                .doOnError(error -> log.error(error.getMessage()))
                .subscribe();

        SleepUtils.sleep(3);

        redis.convertAndSend(CHANNEL, "你好").block();

        SleepUtils.sleep(1);
        log.info("完成了！！！！");
    }


    /**
     *
     */
    @Test
    void test02() {
        redis.scan(ScanOptions.scanOptions()
                        .match("test20:*")
                        .count(100)
                        .build())
                .doOnNext(System.out::println)
                .blockLast();
    }
}
