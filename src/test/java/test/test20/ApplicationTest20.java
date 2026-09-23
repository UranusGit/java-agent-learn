package test.test20;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.test.context.ActiveProfiles;


@SpringBootApplication
@ActiveProfiles("test20")
public class ApplicationTest20 {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationTest20.class,args);
    }
}
