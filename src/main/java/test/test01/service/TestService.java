package test.test01.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
@Slf4j
public class TestService {
    public Mono<String> test() {
        log.info("正在执行Service方法");
        return Mono.just("你好，我正在调用接口");
    }
}
