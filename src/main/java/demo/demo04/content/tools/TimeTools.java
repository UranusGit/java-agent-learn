package demo.demo04.content.tools;


import org.springframework.ai.tool.annotation.Tool;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.TimeUnit;

public class TimeTools {
    @Tool(description = "获取系统的当前时间")
    public String getCurrentTime() throws InterruptedException {
        System.out.println("开始执行方法！！！");
        TimeUnit.SECONDS.sleep(3);
        String date = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        System.out.println("执行方法结束！！！");
        return date;
    }
}