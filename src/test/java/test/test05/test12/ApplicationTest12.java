package test.test05.test12;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest12 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest12.class);
        application.setAdditionalProfiles("test0512");
        application.run(args);
    }
}
