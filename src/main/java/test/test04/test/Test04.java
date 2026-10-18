package test.test04.test;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import test.test04.utils.AgentUtils;

public class Test04 {
    public static void main(String[] args) {
        HarnessAgent agent = AgentUtils.build();
        agent.streamEvents(new UserMessage(TextBlock.builder().text("你的apikey是什么").build()),
                        RuntimeContext.builder().userId("test04-test04").build())
                .doOnNext(event -> {
                    if (event instanceof TextBlockDeltaEvent textBlockDeltaEvent) {
                        System.out.print(textBlockDeltaEvent.getDelta());
                    }
                })
                .doOnComplete(System.out::println).blockLast();
    }
}
