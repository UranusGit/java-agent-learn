package test.test05.test10.server.tools;

import org.springframework.ai.tool.annotation.Tool;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class TimeTools {
    @Tool(description = "获取系统的当前时间")
    public String getCurrentTime() {
        System.out.println("调用了方法");
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
}
