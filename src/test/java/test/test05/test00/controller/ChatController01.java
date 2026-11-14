package test.test05.test00.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.Map;


/**
 * 多租户 SaaS 的 ChatClient 派生——`mutate()` 复制基线，只改差异项
 * 每个租户一份专属 Client——从同一基线 mutate() 派生（§10.1）。
 * 基线 Bean 全租户共享，租户差异（人格/模型/预算）封在派生工厂内，
 * 调用方只说"租户号 + 问题"，感知不到派生过程。
 */
@RestController
@RequestMapping("/test01")
public class ChatController01 {
    private final ChatClient chat;
    private final Map<String, ChatClient> cache = new HashMap<>();

    public ChatController01(ChatClient chat) {
        this.chat = chat;
    }

    @GetMapping
    public Flux<String> chat(@RequestParam String id, @RequestParam String message) {
        return forTenant(profileOf(id)).prompt()
                .user(message)
                .stream().content();
    }

    private ChatClient forTenant(TenantProfile profile) {
        return cache.computeIfAbsent(profile.id(), id -> {
            ChatClient.Builder builder = chat.mutate();
            builder.defaultSystem(s -> s.text(profile.persona())
                    .param("name", profile.name()));
            builder.defaultOptions(ChatOptions.builder()
                    .model(profile.modelId)
                    .maxTokens(profile.maxTokens()));
            return builder.build();
        });
    }

    private TenantProfile profileOf(String id) {
        return switch (id) {
            // 免费租户：轻量客服人格 + 标准模型 + 小输出预算
            case "acme" ->
                    new TenantProfile("acme", "acme", "你是 {name} 公司的在线客服，回答不超过 30 字", "deepseek-flash", 200);
            // 付费租户：资深顾问人格 + 大输出预算（模型名按租户档位写死在画像里，真实系统在此按档位换模型）
            case "globex" ->
                    new TenantProfile("globex", "globex", "你是 {name} 集团的资深顾问，回答不超过 60 字", "deepseek-flash", 500);
            default -> new TenantProfile(id, id, "你是 {name} 公司的在线客服，回答不超过 30 字", "deepseek-flash", 200);
        };
    }

    private record TenantProfile(String id, String name, String persona, String modelId, int maxTokens) {
    }
}
