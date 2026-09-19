package demo.demo04;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScan("demo.demo04.mapper")
public class ApplicationDemo04 {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationDemo04.class, args);
    }
}
