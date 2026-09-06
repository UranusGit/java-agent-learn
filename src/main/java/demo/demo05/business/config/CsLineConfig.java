package demo.demo05.business.config;

import demo.demo05.business.service.CsToolsService;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

@Configuration
public class CsLineConfig {
    private final RestClient http = RestClient.create();

    private final ObjectMapper objectMapper;

    public CsLineConfig(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    void registerTools() {
        try {
            http.post()
                    .uri("http://localhost:8081/demo05/toolhub/register")
                    .body(Map.of("businessLine", "cs",
                            "tools", List.of(Map.of("name", "ticket-create",
                                    "description", "帮助用户创建一个工单",
                                    "inputSchema", objectMapper.writeValueAsString(CsToolsService.TICKET_CREATE_SCHEMA)))))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            throw new IllegalArgumentException("客服线工具自注册失败", e);
        }
    }
}
