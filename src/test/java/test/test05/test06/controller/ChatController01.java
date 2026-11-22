package test.test05.test06.controller;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test06.content.TicketCategory;

/**
 *
 */
@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder) {
        this.chat = builder.build();
    }

    @GetMapping("/chat")
    public TicketClassification chat(String message) {
        String systemMessage = """
                你是 ITSM 工单分类助手。把工单文本分到唯一类别：
                ACCOUNT_BILLING（账务与订阅）、NETWORK_FAULT（网络故障）、DATA_PROBLEM（数据问题）、
                CONSULTATION（使用咨询）、COMPLAINT（投诉）、OTHER（其他）。
                同时判断是否转人工、给 0-1 置信度与一句话依据。
                """;
        TicketClassification result = chat.prompt()
                .system(systemMessage)
                .user(message)
                .call()
                .entity(TicketClassification.class);
        System.out.println("result = " + result);

        return result;
    }

    public record TicketClassification(
            @JsonPropertyDescription("工单一级分类，必须去 TicketCategory 枚举值之一")
            TicketCategory category,
            @JsonPropertyDescription("是否转人工处理")
            boolean needHuman,
            @JsonPropertyDescription("0-1 的置信度")
            double confidence,
            @JsonPropertyDescription("一句话分类依据")
            String reasoning
    ) {
    }
}
