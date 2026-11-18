package test.test05.test02;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 02-Advisor链与拦截器.md
 */
@SpringBootApplication
public class ApplicationTest0502 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest0502.class);
        application.setAdditionalProfiles("test0500");
        application.run(args);
    }
}
