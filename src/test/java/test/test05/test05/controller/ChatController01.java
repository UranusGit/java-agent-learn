package test.test05.test05.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test05.config.RedisMemoryRepository;

/**
 * 场景一：整合redis进行memory的持久化存储
 */
@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;

    public ChatController01(ChatClient.Builder builder, RedisMemoryRepository repository) {
        this.chat = builder.defaultAdvisors(
                MessageChatMemoryAdvisor
                        .builder(MessageWindowChatMemory.builder()
                                .chatMemoryRepository(repository)
                                .maxMessages(20)
                                .build())
                        .build()
        ).build();
    }

    @GetMapping("/chat")
    public String chat(String message, String session) {
        return chat.prompt()
                .user(message)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, session))
                .call()
                .content();
    }
}
