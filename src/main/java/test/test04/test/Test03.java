package test.test04.test;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import test.test04.utils.AgentUtils;

/**
 * 多轮会话
 */
public class Test03 {
    public static void main(String[] args) {
        try (HarnessAgent agent = AgentUtils.build()) {
            RuntimeContext context = RuntimeContext.builder()
                    .userId("test01-test03")
                    .sessionId("test01-test03")
                    .build();
            agent.streamEvents(new UserMessage("你好"), context)
                    .doOnNext(event -> {
                        if (event.getType() == AgentEventType.TEXT_BLOCK_DELTA) {
                            System.out.println(((TextBlockDeltaEvent) event).getDelta());
                        }
                    })
                    .blockLast();

            System.out.println("============");

            agent.streamEvents(new UserMessage("我刚刚问了什么"), context)
                    .doOnNext(event -> {
                        if (event.getType() == AgentEventType.TEXT_BLOCK_DELTA) {
                            System.out.println(((TextBlockDeltaEvent) event).getDelta());
                        }
                    })
                    .blockLast();
        }
    }
}
