package test.test05.test06.controller;

import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test06.content.TicketCategory;
import tools.jackson.databind.ObjectMapper;

/**
 * 场景二：使用 BeanOutputConverter 的能力完成 json -> object 的转化
 */
@RestController
@RequestMapping("/test02")
public class ChatController02 {
    @GetMapping("/chat")
    public ChatController01.TicketClassification chat() {
        ChatController01.TicketClassification classification = new ChatController01.TicketClassification(
                TicketCategory.other, false, 0.87, "测试使用的"
        );
        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(classification);
        BeanOutputConverter<ChatController01.TicketClassification> converter = new BeanOutputConverter<>(ChatController01.TicketClassification.class);
        ChatController01.TicketClassification c = converter.convert(json);
        System.out.println("c = " + c);
        return c;
    }
}
