package test.test05.test08;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 08-SSE流式通信.md
 */
@SpringBootApplication
public class ApplicationTest01 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest01.class);
        application.setAdditionalProfiles("test0501");
        application.run(args);
    }
}
