package test.test20.test;

import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.ReactiveStreamOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.stream.StreamReceiver;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@SpringBootTest
@ActiveProfiles("test20")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Slf4j
public class Test03 {
    private static final String key = "test20:stream:chat:s-1";
    private final ReactiveStringRedisTemplate redis;
    private final ReactiveRedisConnectionFactory factory;
    private final ReactiveStreamOperations<String, String, String> stream;

    public Test03(ReactiveStringRedisTemplate redis, ReactiveRedisConnectionFactory factory) {
        this.redis = redis;
        this.stream = redis.opsForStream();
        this.factory = factory;
    }

    /**
     * XADD --- ID 自动生成，返回 RecordId 回执
     */
    @Test
    void test01() {
        for (int i = 0; i < 100; i++) {
            RecordId recordId = stream
                    .add(key, Map.of("id", UUID.randomUUID().toString(), "value", String.valueOf(i)))
                    .block();

            if (recordId != null) {
                log.info("写回回执：{}", recordId.getValue());
            }
        }
    }

    /**
     * 全量回放 + 断点补发  -- 一次区间读
     */
    @Test
    void test02() {
        stream.range(key, Range.unbounded())
                .doOnNext(record -> log.info("{} {}", record.getId().getValue(), record.getValue()))
                .blockLast();

        // 断点补发
        List<MapRecord<String, String, String>> all = stream
                .range(key, Range.unbounded())
                .collectList()
                .block();
        String cursor = all.get(1).getId().getValue();

        log.info("{} 之后补发！", cursor);

        stream
                .range(key, Range.unbounded())
                .doOnNext(record -> log.info("补发 {}  {}", record.getId().getValue(), record.getValue()))
                .blockLast();
    }

    /**
     * 元信息：最新ID + XLEN 对账
     */
    @Test
    void test03() {
        String latest = stream
                .reverseRange(key, Range.unbounded())
                .next()
                .map(record -> record.getId().getValue())
                .defaultIfEmpty("")
                .block();
        Long len = stream.size(key).block();

        log.info("最新ID {}，流长度 {}", latest, len);
    }

    /**
     * 消费者组 建组 → 组内读 → ACK签收
     */
    @Test
    void test04() {
        String group = "g-demo20";
        // 建组  ReadOffset.from("0") = 组位移从流首，历史消息也会收，组已存在报 BUSYGROUP -- 幂等忽略
        stream.createGroup(key, ReadOffset.from("0"), group)
                .onErrorResume(e -> Mono.empty())
                .block();

        // 组内读
        List<MapRecord<String, String, String>> batch = stream.read(Consumer.from(group, "c1"),
                        StreamReadOptions.empty().count(10),
                        StreamOffset.create(key, ReadOffset.lastConsumed()))
                .collectList().block();

        for (MapRecord<String, String, String> record : batch) {
            log.info("消费并签收：{}，结果是：{}", record.getId().getValue(), record.getValue());
            stream.acknowledge(key, group, record.getId()).block();
        }
    }

    /**
     * BLOCK 的 ”挂住-唤醒“：先挂一条 BLOCK 读。1秒后 XADD --- 看它立即醒来（非轮询）
     */
    @Test
    void test05() throws InterruptedException {
        String key = "test20:stream:block-test20";
        String group = "g-block";
        stream.createGroup(key, ReadOffset.from("0"), group)
                .onErrorResume(e -> Mono.empty())
                .block();

        Flux<MapRecord<String, String, String>> before = stream.range(key, Range.unbounded());
        // StreamReceive = 永续“读到即再挂下一条”的循环；它自管专属连接
        // 千万别用opsForStream().read(BLOCK) 做这件事，block会卡死lettuce 共享连接上的其他命令
        Flux<MapRecord<String, String, String>> flux = StreamReceiver.create(factory)
                .receive(Consumer.from(group, "c1"),
                        StreamOffset.create(key, ReadOffset.lastConsumed()));

        Disposable sub = Flux.concat(before, flux)
                .doOnNext(record -> log.info("{} ======= {}", record.getId().getValue(), record.getValue()))
                .subscribe();


        Thread.sleep(5000);

        long t0 = System.currentTimeMillis();

        stream.add(key, Map.of("ping", "1"))
                .block();
        Thread.sleep(3000);
        sub.dispose();  // 学习收尾，取消订阅
        log.info("时间消耗 {} 完成！！！", System.currentTimeMillis() - t0);
    }

    /**
     * 非组直读
     */
    @Test
    void test06() throws InterruptedException {
        String key = "test20:stream:direct-test20";
        // 从头开始消费，然后开始继续监听
        Disposable sub = StreamReceiver.create(factory)
                .receive(StreamOffset.latest(key))
                .doOnNext(record -> log.info("{} ======= {}", record.getId().getValue(), record.getValue()))
                .subscribe();

        Thread.sleep(5000);
        stream.add(key, Map.of("test20", "2"),
                RedisStreamCommands.XAddOptions.maxlen(1)).subscribe();
        Thread.sleep(2000);
        sub.dispose();
        log.info("完成！！！");
    }


    /**
     * 多组消费
     */
    @Test
    void test07() throws InterruptedException {
        String key = "test20:test07:stream:direct-test20";
        stream.createGroup(key, "group01").block();
        stream.createGroup(key, "group02").block();

        Disposable sub1 = StreamReceiver.create(factory)
                .receive(Consumer.from("group01", "c1"),
                        StreamOffset.create(key, ReadOffset.lastConsumed()))
                .doOnNext(record -> {
                    log.info("group01 c1 {} ======= {}", record.getId().getValue(), record.getValue());
                    stream.acknowledge(key, "group01", record.getId()).block();
                })
                .subscribe();

        Disposable sub2 = StreamReceiver.create(factory)
                .receive(Consumer.from("group01", "c2"),
                        StreamOffset.create(key, ReadOffset.lastConsumed()))
                .doOnNext(record -> {
                    log.info("group01 c2 {} ======= {}", record.getId().getValue(), record.getValue());
                    stream.acknowledge(key, "group01", record.getId()).block();
                })
                .subscribe();

        Disposable sub3 = StreamReceiver.create(factory)
                .receive(Consumer.from("group02", "c1"),
                        StreamOffset.create(key, ReadOffset.lastConsumed()))
                .doOnNext(record -> {
                    log.info("group02 c1 {} ======= {}", record.getId().getValue(), record.getValue());
                    stream.acknowledge(key, "group02", record.getId()).block();
                })
                .subscribe();

        Thread.sleep(5000);
        stream.add(key, Map.of("test20", "2"),
                RedisStreamCommands.XAddOptions.maxlen(1)).block();
        Thread.sleep(2000);
        sub1.dispose();
        sub2.dispose();
        sub3.dispose();
        log.info("完成！！！");
    }
}

