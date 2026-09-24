package test.test20.controller;

import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.data.redis.domain.geo.Metrics;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.util.Random;

@SpringBootTest
@ActiveProfiles("test20")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Slf4j
public class Test02 {
    private final ReactiveStringRedisTemplate redis;

    public Test02(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }


    /**
     * 签到：setBit 返回旧值 = 是否首次已写入与判重一次完成
     */
    @Test
    void test01() {
        String key = getCheckinKey(LocalDate.now());
        Random random = new Random();


        for (int i = 1; i < 3000; i++) {
            int userId = random.nextInt(10000);
            Boolean first = redis.opsForValue().setBit(key, userId, true).block();
            log.info("{} 首次签到？{}", userId, Boolean.FALSE.equals(first));
        }
    }


    /**
     * 获取签到总数
     */
    @Test
    void test02() {
        String key = getCheckinKey(LocalDate.now());
        Long count = redis.execute(connection -> connection.stringCommands()
                .bitCount(redis.getSerializationContext().getKeySerializationPair().write(key))).blockLast();

        log.info("今天签到 {}", count);
    }

    /**
     * 连续三日签到
     */
    @Test
    void test03() {
        int userId = 1001;
        LocalDate today = LocalDate.now();
        Mono<Boolean> d0 = redis.opsForValue().getBit(getCheckinKey(today), userId);
        Mono<Boolean> d1 = redis.opsForValue().getBit(getCheckinKey(today.minusDays(1)), userId);
        Mono<Boolean> d2 = redis.opsForValue().getBit(getCheckinKey(today.minusDays(2)), userId);

        Boolean row = Mono.zip(d0, d1, d2) // zip 并发读三天，时延=一次位读；串行 concat 是这样的三倍
                .map(t -> t.getT1() && t.getT2() && t.getT3())
                .block();

        log.info("用户连续三天签到？{}", row);
    }

    /**
     * 来访登记 + 独立访客估算：HLL 内部去重，同一访客刷多次只计算一次（12KB 换一个带误差的计数）
     */
    @Test
    void test04() {
        String key = getVisitorsKey(LocalDate.now());
        redis.opsForHyperLogLog().add(key, "u-1", "u-2", "u-3").block();
        redis.opsForHyperLogLog().add(key, "u-1").block();

        Long unique = redis.opsForHyperLogLog().size(key).block();

        log.info("今日访客：{}", unique);
    }

    /**
     * 近三天合并独立数：size 多 key 形态 = 跨 key 并集估算，不产生中间落盘key
     */
    @Test
    void test05() {
        LocalDate today = LocalDate.now();
        String k1 = getVisitorsKey(today);
        String k2 = getVisitorsKey(today.minusDays(1));
        Long merged = redis.opsForHyperLogLog().size(k1, k2).block();

        log.info("这两天总共的访客：{}", merged);
    }


    /**
     * 门店登记 + 半径搜索”附近门店“：结果自带距离、按近到远排好
     */
    @Test
    void test06() {
        String key = getGeoKey(LocalDate.now());
        // 参数顺序注意：Point(经度, 纬度)——与地理习惯(纬度,经度)相反，写反了检索结果会漂到海里
        redis.opsForGeo().add(key, new Point(116.40, 39.90), "store-bj").block();
        redis.opsForGeo().add(key, new Point(121.47, 31.23), "store-sh").block();
        redis.opsForGeo().add(key, new Point(113.26, 23.13), "store-gz").block();

        redis.opsForGeo()   // 以北京坐标为参考点，1500km 半径内找门店
                .search(key,
                        // 参考点：GeoReference 没有 fromPoint——正确方法是 fromCoordinate（javap 实证）
                        GeoReference.fromCoordinate(new Point(116.40, 39.90)),
                        new Distance(1500, Metrics.KILOMETERS),
                        // ★ 必须带 args：不带时 Redis 不算距离，GeoResult.getDistance() 恒为 0（实测复现）
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                                .includeDistance()      // 要距离：GEOSEARCH 才发 WITHDIST
                                .sortAscending())       // 要排序：按近到远，就近检索的本意
                .doOnNext(r -> System.out.println(
                        r.getContent().getName() + " @ " + r.getDistance().getValue() + " km"))
                .blockLast();
        // 两 member 距离：GEODIST 独立命令，与 WITHDIST 同一 geohash 计算源，数字可互相印证
        Double d = redis.opsForGeo().distance(key, "store-bj", "store-sh", Metrics.KILOMETERS)
                .map(Distance::getValue).block();
        System.out.println("bj -> sh = " + d + " km");
    }


    private String getCheckinKey(LocalDate day) {
        return ("test01:bitmap:checkin:" + day).replace("-", "");
    }

    private String getVisitorsKey(LocalDate day) {
        return ("test01:bitmap:visitors:" + day).replace("-", "");
    }

    private String getGeoKey(LocalDate day) {
        return ("test01:geo:stores:" + day).replace("-", "");
    }
}
