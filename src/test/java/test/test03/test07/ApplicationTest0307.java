package test.test03.test07;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 08-跨服务流与RedisStreams背压.md
 */
@SpringBootApplication
public class ApplicationTest0307 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0307.class);
        application.setAdditionalProfiles("test0302");
        application.run(args);
    }
}
