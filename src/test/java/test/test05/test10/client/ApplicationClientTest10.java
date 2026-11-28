package test.test05.test10.client;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class ApplicationClientTest10 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationClientTest10.class);
        application.setAdditionalProfiles("client-test0510");
        application.run(args);
    }
}
