package demo.demo05.business.config;

import demo.demo05.business.service.KmToolsService;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

@Configuration
public class KmLineConfig {
    private final RestClient http = RestClient.create();

    private final ObjectMapper objectMapper;

    public KmLineConfig(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    void registerTools() {
        try {
            http.post()
                    .uri("http://localhost:8081/demo05/toolhub/register")
                    .body(Map.of("businessLine", "km",
                            "tools", List.of(Map.of("name", "doc-search",
                                    "description", "根据关键词对集团知识库进行检索",
                                    "inputSchema", objectMapper.writeValueAsString(KmToolsService.DOC_SEARCH_SCHEMA)))))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            throw new IllegalArgumentException("知识线工具自注册失败", e);
        }
    }
}
