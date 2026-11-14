package test.test05.test00.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 模板化文案生成——模板与参数分离，运营改文案不动代码
 * 文案模板与业务参数分离（§5.2 路径一）——运营改模板措辞不动代码，
 *
 */
@RestController
@RequestMapping("/test03")
public class ChatController03 {
    private static final String template = """
            你是电商文案写手。请为商品「{product}」写一段 {tone} 风格的推广文案，
            图书买点：{message}。最少500字，直接给文案正文，不要解释。
            """;
    private final ChatClient chat;

    public ChatController03(ChatClient chat) {
        this.chat = chat;
    }

    @GetMapping("/chat")
    public Flux<String> chat(@RequestParam String product, @RequestParam String tone, @RequestParam String message) {
        return chat.prompt()
                .user(u -> u.text(template)
                        .param("product", product)
                        .param("tone", tone)
                        .param("message", message))
                .stream().content();
    }
}
