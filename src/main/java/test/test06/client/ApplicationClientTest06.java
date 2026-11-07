package test.test06.client;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * MCP Client的基本使用
 */
@SpringBootApplication
public class ApplicationClientTest06 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationClientTest06.class);
        application.setAdditionalProfiles("test06-client");
        application.run(args);
    }
}
