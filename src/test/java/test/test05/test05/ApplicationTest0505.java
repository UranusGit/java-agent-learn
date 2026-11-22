package test.test05.test05;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 05-ChatMemory持久化与工业级记忆存储.md
 */
@SpringBootApplication
public class ApplicationTest0505 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0505.class);
        application.setAdditionalProfiles("test0502");
        application.run(args);
    }
}
