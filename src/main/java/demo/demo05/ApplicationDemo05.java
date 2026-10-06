package demo.demo05;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScan("demo.demo05.platform.mapper")
public class ApplicationDemo05 {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationDemo05.class, args);
    }
}
