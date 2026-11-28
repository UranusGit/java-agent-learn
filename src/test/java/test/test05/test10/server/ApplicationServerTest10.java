package test.test05.test10.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 10-MCP协议.md
 */
@SpringBootApplication
public class ApplicationServerTest10 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationServerTest10.class);
        application.setAdditionalProfiles("server-test0510");
        application.run(args);
    }
}
