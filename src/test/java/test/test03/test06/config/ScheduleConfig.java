package test.test03.test06.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

@Configuration
public class ScheduleConfig {
    @Bean(destroyMethod = "dispose")
    public Scheduler vendorAScheduler() {
        return Schedulers.newBoundedElastic(
                4, // threads：对渠道 A 的并发上限
                50, // queued： 突发判对深度
                "vendor-a-worker", // 线程名前缀，日志/线程 dump 一眼可辨
                60, // 空闲 60s 回收 + daemon
                true
        );
    }
}
