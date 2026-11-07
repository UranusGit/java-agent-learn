package test.test06.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationServerTest06 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationServerTest06.class);
        application.setAdditionalProfiles("test06-server");
        application.run(args);
    }
}
