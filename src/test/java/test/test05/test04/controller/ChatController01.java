package test.test05.test04.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 客服工单多轮续聊——第二轮答案认识第一轮的订单号，状态管理才算生效
 * 同一个 CONVERSATION_ID 连打两轮：第一轮种下订单号上下文，第二轮追问"上面说的订单"。
 * 看的不是模型文采，是控制台的消息轨迹——两轮之后窗口里凑齐 4 条、顺序确定。
 */
@RestController
@RequestMapping("/test01")
@Slf4j
public class ChatController01 {
    private final ChatClient chat;
    private final ChatMemory memory;

    public ChatController01(ChatClient.Builder builder, ChatMemory memory) {
        this.memory = memory;
        this.chat = builder
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(memory)
                        .build())
                .build();
    }

    @GetMapping("/chat")
    public String chat() {
        String session = "memory-test01";

        // 第一轮
        String first = chat.prompt()
                .user("我的订单号是 ORD-2024-8899，已发货但外箱破损。请记住这个订单号。")
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, session))
                .call()
                .content();
        log.info("[场景一] 第一轮完成：窗口 {} 条消息", memory.get(session).size());

        // 第二轮
        String second = chat.prompt()
                .user("我要给上面说的订单进行换货，需要提供哪些信息？")
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, session))
                .call()
                .content();
        log.info("[场景二] 第二轮完成：窗口：{} 条消息", memory.get(second).size());

        for (Message message : memory.get(session)) {
            log.info("[message] {} {}", message.getMessageType(), message.getText());
        }
        return second;
    }
}
