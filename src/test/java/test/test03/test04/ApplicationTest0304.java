package test.test03.test04;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 03-Sinks详解.md
 */
@SpringBootApplication
public class ApplicationTest0304 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0304.class);
        application.setAdditionalProfiles("test0301");
        application.run(args);
    }
}
