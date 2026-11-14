package test.test05.test00;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 00-ChatClient企业级全量样例.md
 */
@SpringBootApplication
public class ApplicationTest0500 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0500.class);
        application.setAdditionalProfiles("test0500");
        application.run(args);
    }
}
