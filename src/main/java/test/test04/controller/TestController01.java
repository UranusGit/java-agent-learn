package test.test04.controller;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import test.test04.utils.AgentUtils;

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
    public Flux<String> stream(String message){
        RuntimeContext context = RuntimeContext.builder()
                .userId("test04-stream-user01")
                .sessionId("test04-stream-session01")
                .build();
        return Flux.using(
                AgentUtils::build,
                agent->agent.streamEvents(new UserMessage(message),context)
                        .filter(event->event.getType()== AgentEventType.TEXT_BLOCK_DELTA)
                        .map(event->((TextBlockDeltaEvent)event).getDelta())
                        .doOnNext(System.out::println),
                HarnessAgent::close
        );
    }
}
