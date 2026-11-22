package test.test05.test06;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 06-结构化输出.md
 */
@SpringBootApplication
public class ApplicationTest0506 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0506.class);
        application.setAdditionalProfiles("test0501");
        application.run(args);
    }
}
