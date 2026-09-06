package demo.demo05.business.controller;

import demo.demo05.business.service.CsToolsService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

@RestController
@RequestMapping("/demo05/business/cs/tools")
@Slf4j
public class CsToolController {

    private final ObjectMapper objectMapper;

    private final CsToolsService tools;

    public CsToolController(ObjectMapper objectMapper, CsToolsService tools) {
        this.objectMapper = objectMapper;
        this.tools = tools;
    }

    @GetMapping
    public List<DaToolController.ToolSpec> list() {
        return List.of(new DaToolController.ToolSpec("ticket-create", "帮助用户创建一个工单",
                schema()));
    }

    @PostMapping("/execute")
    public String execute(@RequestBody DaToolController.ExecuteRequest req) {
        log.info("现在正在执行:{}，参数为：{}", req.name(), req.arguments());
        return tools.execute(req.name(), req.arguments());
    }

    private String schema() {
        try {
            return objectMapper.writeValueAsString(CsToolsService.TICKET_CREATE_SCHEMA);
        } catch (Exception e) {
            throw new IllegalArgumentException("schema 序列化失败", e);
        }
    }
}
