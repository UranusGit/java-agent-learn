package test.test05.test01;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 场景一 链路分段耗时观测 / 场景二 观测日志排障 / 场景三 链上问题定位演练
 */
@SpringBootApplication
public class ApplicationTest0501 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0501.class);
        application.setAdditionalProfiles("test0500");
        application.run(args);
    }
}
