package test.test05.test09;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 09-流式执行链源码解析.md
 */
@SpringBootApplication
public class ApplicationTest09 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest09.class);
        application.setAdditionalProfiles("test0501");
        application.run(args);
    }
}
