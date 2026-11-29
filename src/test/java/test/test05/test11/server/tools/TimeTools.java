package test.test05.test11.server.tools;

import org.springframework.ai.mcp.annotation.McpArg;
import org.springframework.ai.mcp.annotation.McpComplete;
import org.springframework.ai.mcp.annotation.McpPrompt;
import org.springframework.ai.mcp.annotation.McpResource;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Stream;

/**
 * 注解扫描是「类级扫到、方法级过滤」——只要类是容器 Bean（@Component）就会被扫到，
 * 但 provider 逐方法检查返回类型：yaml type=async 时 starter 自动装配 AsyncMcpToolProvider，
 * 其谓词 filterNonReactiveReturnTypeMethod 只放行 Mono/Flux；返回 String 的方法被静默剔除不注册。
 * WARN（No tool methods found）只在整个 Bean 一个合格方法都没有时才打——所以注册与否以 tools/list 实际为准。
 * 这是 MCP SDK 自己的约定，与 WebFlux 框架无关（Mono 只是 Reactor 类型，不代表用了 WebFlux）；
 * type=sync 时反过来：只放行阻塞返回类型，返回 Mono 会被过滤。
 * 两条修复路（结果等价）：方法返回 Mono<String>（保持 async）或 yaml type 改 sync（保持 String）。
 */
@Component
public class TimeTools {
    @McpTool(description = "获取系统的当前时间")
    // ★ 注意：当前返回 String，在 type=async 下会被 AsyncMcpToolProvider 过滤掉——tools/list 看不到本工具
    public Mono<String> getCurrentTime() {
        return Mono.just(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
    }

    @McpPrompt(name = "tone-prompt", description = "用户助手语气提示词")
    public Mono<String> persona(@McpArg(description = "用户角色") String role, @McpArg(description = "回复时需要用的语气") String tone) {
        return Mono.just("你是一个 %s 助手，给我使用 %s 的语气回答".formatted(role, tone));
    }

    @McpResource(name = "mcp-resource", uri = "test-001",
            description = "背压结合 LLM 流式输出的基础 Demo 学习文档全文")
    public Mono<String> documents() throws IOException {
        return Mono.just(Files.readString(Path.of("学习文档", "背压结合LLM流式输出-基础Demo.md")));
    }

    /**
     * Completions 原语：不产内容只产候选——用户在宿主界面填模板参数打到一半，
     */
    @McpComplete(prompt = "tone-prompt")
    public Mono<List<String>> toneSuggestions(String prefix) {
        return Mono.just(Stream.of("亲切热情", "正式专业", "幽默轻松", "简洁直接")
                .filter(tone -> tone.startsWith(prefix))
                .toList()
        );
    }
}
