package test.test15;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest15 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest15.class);
        application.setAdditionalProfiles("test15");
        application.run(args);
    }
}
