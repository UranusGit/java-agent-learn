package demo.demo05.business.service;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class CsToolsService {
    public static final DaToolsService.JsonSchema TICKET_CREATE_SCHEMA = new DaToolsService.JsonSchema(
            "object", Map.of("name", new DaToolsService.PropertySpec("string")), List.of("name")
    );

    public String execute(String name, String arguments) {
        return switch (name) {
            case "ticket-create" -> createTicket(arguments);
            default -> "未知工具：" + name;
        };
    }

    private String createTicket(String arguments) {
        return "ticket-" + Integer.toHexString(arguments.hashCode());
    }
}
