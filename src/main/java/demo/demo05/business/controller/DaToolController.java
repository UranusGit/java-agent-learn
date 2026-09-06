package demo.demo05.business.controller;

import demo.demo05.business.service.DaToolsService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

@RestController
@RequestMapping("/demo05/business/da/tools")
@Slf4j
public class DaToolController {

    private final ObjectMapper objectMapper;

    private final DaToolsService tools;

    public DaToolController(ObjectMapper objectMapper, DaToolsService tools) {
        this.objectMapper = objectMapper;
        this.tools = tools;
    }

    @GetMapping
    public List<ToolSpec> list() {
        return List.of(new ToolSpec("sql-query", "对数据库仓库执行只读 SQL 查询，返回结果行。仅支持 SELECT，禁止写操作",
                schema()));
    }

    @PostMapping("/execute")
    public String execute(@RequestBody ExecuteRequest req) {
        log.info("现在正在执行:{}，参数为：{}", req.name(), req.arguments());
        return tools.execute(req.name(), req.arguments());
    }

    private String schema() {
        try {
            return objectMapper.writeValueAsString(DaToolsService.SQL_QUERY_SCHEMA);
        } catch (Exception e) {
            throw new IllegalArgumentException("schema 序列化失败", e);
        }
    }

    /**
     * 工具清单条目：名字 + 给 LLM 看的描述 + 入参 JSON schema （线格式是字符串，由 record 序列化而来）
     *
     * @param name
     * @param description
     * @param inputSchema
     */
    public record ToolSpec(String name, String description, String inputSchema) {

    }

    public record ExecuteRequest(String name, String arguments) {

    }
}
