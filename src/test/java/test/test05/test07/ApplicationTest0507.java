package test.test05.test07;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 07-工具调用进阶与ToolCallingManager.md
 */
@SpringBootApplication
public class ApplicationTest0507 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0507.class);
        application.setAdditionalProfiles("test0501");
        application.run(args);
    }
}
