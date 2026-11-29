package test.test05.test11.client;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationClientTest11 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationClientTest11.class);
        application.setAdditionalProfiles("client-test0510-01");
        application.run(args);
    }
}
