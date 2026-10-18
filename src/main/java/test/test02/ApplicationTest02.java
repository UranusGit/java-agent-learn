package test.test02;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.service.registry.HttpServiceGroup;
import org.springframework.web.service.registry.ImportHttpServices;
import test.test02.exchange.ToolsExchange;

/**
 * 远程工具调用
 */
@SpringBootApplication
@ImportHttpServices(group = "tools", types = {ToolsExchange.class}, clientType = HttpServiceGroup.ClientType.WEB_CLIENT)
public class ApplicationTest02 {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationTest02.class, args);
    }
}
