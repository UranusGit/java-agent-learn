package test.test05.test04;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationTest0504 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0504.class);
        application.setAdditionalProfiles("test0501");
        application.run(args);
    }
}
