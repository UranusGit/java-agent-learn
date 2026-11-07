package test.test06.server.tools;


import org.springframework.ai.mcp.annotation.McpArg;
import org.springframework.ai.mcp.annotation.McpPrompt;
import org.springframework.ai.mcp.annotation.McpResource;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@Component
public class TimeTools {
    @Tool(description = "获取系统的当前时间")
    public String getCurrent() {
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    // Resources：只读数据源。LLM 不会自动看到它——由你的应用代码决定何时读取注入
    @McpResource(name = "current-time", uri = "time://now",
            description = "当前系统时间（只读资源，演示 Resources 能力）",
            mimeType = "text/plain")
    public String currentTime() {
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    // Prompts：预定义模板。带一个参数，客户端 getPrompt 时按名实例化
    @McpPrompt(name = "role_tone",
            description = "回复用户问题的角色")
    public String role(
            @McpArg(name = "role", description = "角色", required = true) String city) {
        return "请以 " + city + " 的角色回复用户的问题。";
    }
}
