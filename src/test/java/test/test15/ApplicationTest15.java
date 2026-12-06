package test.test15;

import org.mybatis.spring.annotation.MapperScan;
import org.mybatis.spring.annotation.MapperScans;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScans(
        {@MapperScan("test.test15.platform.mapper")}
)
public class ApplicationTest15 {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(ApplicationTest15.class);
        application.setAdditionalProfiles("test15");
        application.run(args);
    }
}
