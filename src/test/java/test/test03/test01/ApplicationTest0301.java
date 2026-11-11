package test.test03.test01;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest0301 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0301.class);
        application.setAdditionalProfiles("test0301");
        application.run(args);
    }
}
