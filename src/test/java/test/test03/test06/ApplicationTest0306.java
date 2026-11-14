package test.test03.test06;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 06-线程模型与调度器.md
 */
@SpringBootApplication
public class ApplicationTest0306 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0306.class);
        application.setAdditionalProfiles("test0301");
        application.run(args);
    }
}
