package test.test20.controller;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.TestConstructor;

import java.util.Map;
import java.util.Objects;

@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class TestController01 {
    private final ReactiveStringRedisTemplate redis;

    public TestController01(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    @Test
    void test01() {
        Boolean ok = redis.opsForValue().set("test01", "你好").block();
        System.out.println("set 返回 = " + ok);
        System.out.println("get 返回 = " + redis.opsForValue().get("test01").block());
    }

    @Test
    void test02() {
        // 小对象
        redis.opsForHash()
                .putAll("test02", Map.of("username", "小白", "age", "12"))
                .block();

        String value = Objects.requireNonNull(redis.opsForHash()
                .get("test02", "username").block()).toString();
        System.out.println(value);
    }

    @Test
    void test03() {
        redis.opsForList()          .leftPush("test03","1")          .block();
    }
}
