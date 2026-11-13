package test.test03.test03;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 02-背压与流量控制.md
 */
@SpringBootApplication
public class ApplicationTest0303 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0303.class);
        application.setAdditionalProfiles("test0301");
        application.run(args);
    }
}
