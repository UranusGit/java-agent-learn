package test.test03.test05;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 05-WebFlux进阶实战.md
 */
@SpringBootApplication
public class ApplicationTest0305 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0305.class);
        application.setAdditionalProfiles("test0301");
        application.run(args);
    }
}
