package test.test05.test07.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test07.registry.DynamicToolRegistry;

/**
 * 场景三：不重启上下线一个工具
 * 注册表同时是「模型可见清单源」——ask 每次照注册表当前内容装配工具池，
 * 三次问同一句话，现象对比就是动态注册的全部知识。
 */
@RestController
@RequestMapping("/test03")
public class ChatController03 {
    private final ChatClient chat;
    private final DynamicToolRegistry registry;

    public ChatController03(ChatClient.Builder builder, DynamicToolRegistry registry) {
        this.chat = builder
                .defaultAdvisors(
                        ToolCallingAdvisor.builder()
                                .toolCallingManager(
                                        DefaultToolCallingManager.builder().toolCallbackResolver(registry).build()
                                )
                                .build()
                )
                .build();
        this.registry = registry;
    }

    @GetMapping("/register")
    public void register() {
        ToolCallback tool = FunctionToolCallback.builder(
                        "activity-sales",
                        () -> {
                            System.out.println("xxxxxxxxxxxxxxx");
                            return "双 11 预售专场：跨店每满 300 减 50，前 2 小时支付再享 9 折";
                        }
                ).description("查询当前进行中平台的促销信息")
                .build();
        registry.register(tool);
    }

    @GetMapping("/unregister")
    public void unregister() {
        registry.remove("activity-sales");
    }


    @GetMapping("/chat")
    public String chat(String message) {
        return chat.prompt()
                .user(message)
//                .options(ToolCallingChatOptions.builder().toolCallbacks(registry.listTools()))
                .call()
                .content();
    }
}
