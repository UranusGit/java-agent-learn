package test.test04.controller;

import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.*;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import test.test04.utils.AgentUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

@RestController
@RequestMapping("/test04/test01")
public class TestController01 {
    @GetMapping("/chat")
    public Mono<String> chat(String message) {
        return Mono.using(
                AgentUtils::getAgent,
                harnessAgent -> harnessAgent.call(new UserMessage(message), AgentUtils.getContext("test01")),
                HarnessAgent::close
        ).map(Msg::getTextContent);
    }

    @PostMapping("/stream")
    public Flux<ServerSentEvent<String>> stream(String message) {
        return Flux.using(
                        AgentUtils::getAgent,
                        agent -> agent.streamEvents(new UserMessage(message), AgentUtils.getContext("test01-stream")),
                        HarnessAgent::close
                ).filter(event -> event instanceof TextBlockDeltaEvent)
                .map(event -> ServerSentEvent.<String>builder()
                        .data(((TextBlockDeltaEvent) event).getDelta()).build());
    }

    @PostMapping("/images")
    public Flux<ServerSentEvent<String>> images(String message) throws IOException {
        UserMessage userMessage = UserMessage.builder()
                .content(
                        TextBlock.builder().text(message).build(),
                        ImageBlock.builder().source(Base64Source.builder()
                                .data(Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of("/Volumes/data/视频/IMG_2142.PNG")))).mediaType("image/png")
                                .build()).build()
                ).build();
        return Flux.using(
                        AgentUtils::getAgent,
                        agent -> agent.streamEvents(userMessage, AgentUtils.getContext("test02-stream")),
                        HarnessAgent::close
                ).filter(event -> event instanceof TextBlockDeltaEvent)
                .map(event -> ServerSentEvent.<String>builder()
                        .data(((TextBlockDeltaEvent) event).getDelta()).build());
    }
}
