package test.test20.controller;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;

import java.util.Map;
import java.util.Objects;

@SpringBootTest
@ActiveProfiles("test20")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test01 {
    private final ReactiveStringRedisTemplate redis;

    public Test01(ReactiveStringRedisTemplate redis) {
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
        redis.opsForList().leftPush("test03", "1").block();
        redis.opsForList().leftPush("test03", "2").block();

        String value = redis.opsForList().rightPop("test03").block();
        System.out.println(value);
    }

    @Test
    void test04() {
        redis.opsForSet().add("test04", "1", "2", "1").block();

        System.out.println(redis.opsForSet().isMember("test04", "2").block());
        System.out.println(redis.opsForSet().isMember("test04", "3").block());
    }

    @Test
    void test05() {
        redis.opsForZSet().add("test05", "1", 1).block();
        redis.opsForZSet().add("test05", "2", 0.9).block();

        redis.opsForZSet().scan("test05").doOnNext(c -> System.out.println(c))
                .blockLast();
    }
}
