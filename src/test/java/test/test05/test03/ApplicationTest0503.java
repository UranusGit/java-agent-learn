package test.test05.test03;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 03-Advisor执行链源码.md
 */
@SpringBootApplication
public class ApplicationTest0503 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0503.class);
        application.setAdditionalProfiles("test0500");
        application.run(args);
    }
}
