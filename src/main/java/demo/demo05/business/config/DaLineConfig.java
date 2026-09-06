package demo.demo05.business.config;

import demo.demo05.business.service.DaToolsService;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

@Configuration
public class DaLineConfig {
    private final RestClient http = RestClient.create();

    private final ObjectMapper objectMapper;

    public DaLineConfig(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    void registerTools() {
        try {
            http.post()
                    .uri("http://localhost:8081/demo05/toolhub/register")
                    .body(Map.of("businessLine", "da",
                            "tools", List.of(Map.of("name", "sql-query",
                                    "description", "对集团数据仓库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作",
                                    "inputSchema", objectMapper.writeValueAsString(DaToolsService.SQL_QUERY_SCHEMA)))))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            throw new IllegalArgumentException("数据线工具自注册失败", e);
        }
    }
}
