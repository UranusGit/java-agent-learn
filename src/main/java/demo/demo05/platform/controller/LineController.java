package demo.demo05.platform.controller;

import demo.demo05.platform.service.ToolRegistryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/demo05")
public class LineController {
    private final ToolRegistryService registry;

    public LineController(ToolRegistryService registry) {
        this.registry = registry;
    }

    @GetMapping("/lines")
    public Map<String, List<String>> lines() {
        return registry.getLineToolsNames();
    }
}
