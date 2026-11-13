package test.test03.test02;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 01-Reactor核心.md
 */
@SpringBootApplication
public class ApplicationTest0302 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0302.class);
        application.setAdditionalProfiles("test0301");
        application.run(args);
    }
}
