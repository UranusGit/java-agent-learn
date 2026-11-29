package test.test05.test11.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationServerTest11 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationServerTest11.class);
        application.setAdditionalProfiles("server-test0510");
        application.run(args);
    }
}
