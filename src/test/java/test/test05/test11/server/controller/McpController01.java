package test.test05.test11.server.controller;

import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/controller")
public class McpController01 {
    public final McpAsyncServer server;

    public McpController01(McpAsyncServer server) {
        this.server = server;
    }

    @GetMapping("/tools")
    public Mono<List<String>> tools() {
        return server.listTools()
                .map(McpSchema.Tool::name)
                .collectList();
    }

    @GetMapping("/offline")
    public Mono<Void> offline(String name) {
        return server.removeTool(name)
                .then(server.notifyToolsListChanged());
    }

    @GetMapping("/online")
    public Mono<Void> online() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name("test-001")
                .description("获取用户列表")
                .outputSchema(Map.of(
                        "type", "object",
                        "properties", Map.of("data", Map.of("type", "string")),
                        "required", List.of("data")))
                .build();

        McpServerFeatures.AsyncToolSpecification specification = McpServerFeatures.AsyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, request) -> Mono.just(McpSchema.CallToolResult.builder()
                        // text 通道：模型读的——用户数据要在这里出现
                        .addTextContent("用户列表：诸葛亮（蜀汉丞相），当前共 1 条记录")
                        // structuredContent 通道：程序读的——与 outputSchema 配对，模型看不到
                        .structuredContent(Map.of("data", "诸葛亮"))
                        .build()))
                .build();

        return server.addTool(specification)
                .then(server.notifyToolsListChanged());
    }
}
