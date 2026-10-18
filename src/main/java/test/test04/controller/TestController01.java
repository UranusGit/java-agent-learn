package test.test04.controller;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.*;
import io.agentscope.harness.agent.HarnessAgent;
import org.apache.commons.codec.binary.Base64;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import test.test04.utils.AgentUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@RestController
@RequestMapping("/test04/test01")
public class TestController01 {
    @GetMapping("/content")
    public Mono<String> content(String message) {
        RuntimeContext context = RuntimeContext.builder()
                .userId("test04-content-user01")
                .sessionId("test04-content-session01")
                .build();
        return Mono.using(
                AgentUtils::build,
                agent -> agent.call(new UserMessage(message), context).map(Msg::getTextContent),
                HarnessAgent::close
        );
    }

    @GetMapping("/stream")
    public Flux<ServerSentEvent<String>> stream(String message) throws IOException {
        RuntimeContext context = RuntimeContext.builder()
                .userId("test04-stream-user01")
                .sessionId("test04-stream-session01")
                .build();
        String s = Base64.encodeBase64String(Files.readAllBytes(Path.of("/Volumes/data/视频/7a899e510fb30f2442a71f22c0cfc643ad4bd113a5c2.png")));
        UserMessage userMessage = new UserMessage(
                TextBlock.builder().text("你好，这个图片描述的什么").build(),
                DataBlock.builder().source(Base64Source.builder().data(s).mediaType("image/png").build()).build()
        );
        return Flux.using(
                AgentUtils::build,
                agent -> agent.streamEvents(userMessage, context)
                        .filter(event -> event.getType() == AgentEventType.TEXT_BLOCK_DELTA)
                        .map(event -> {
                            if (event instanceof TextBlockDeltaEvent deltaEvent) {
                                return ServerSentEvent.<String>builder()
                                        .data(deltaEvent.getDelta())
                                        .build();
                            } else {
                                return ServerSentEvent.<String>builder().data("").build();
                            }
                        })
                        .doOnNext(System.out::println),
                HarnessAgent::close
        );
    }
}
