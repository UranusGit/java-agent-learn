package demo.demo05.platform.controller;

import demo.demo05.platform.service.ToolRegistryService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo05/toolhub")
public class ToolhubController {
    private final ToolRegistryService registry;

    public ToolhubController(ToolRegistryService registry) {
        this.registry = registry;
    }

    @PostMapping("/register")
    public Map<String, String> register(@RequestBody RegisterRequest req) {
        registry.register(req.businessLine(), req.tools());
        return Map.of("status", "registered", "line", req.businessLine());
    }

    /**
     * 查询端点：注册表内容接口可观察
     *
     * @return
     */
    @GetMapping("/tools")
    public Map<String, List<String>> tools() {
        return registry.registeredToolName();
    }

    public record RegisterRequest(String businessLine, List<ToolRegistryService.ToolSpec> tools) {

    }
}
