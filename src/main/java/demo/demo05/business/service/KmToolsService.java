package demo.demo05.business.service;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class KmToolsService {
    public static final DaToolsService.JsonSchema DOC_SEARCH_SCHEMA = new DaToolsService.JsonSchema(
            "object", Map.of("keywords", new DaToolsService.PropertySpec("string")), List.of("keywords")
    );

    public String execute(String name, String arguments) {
        return switch (name) {
            case "doc-search" -> createTicket(arguments);
            default -> "未知工具：" + name;
        };
    }

    private String createTicket(String arguments) {
        return "doc-" + Integer.toHexString(arguments.hashCode());
    }
}
