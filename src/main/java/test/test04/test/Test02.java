package test.test04.test;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import test.test04.utils.AgentUtils;

/**
 * 流式输出与多轮记忆
 */
public class Test02 {
    public static void main(String[] args) {
        try (HarnessAgent agent = AgentUtils.build()) {
            RuntimeContext context = RuntimeContext.builder()
                    .userId("test01-test02")
                    .sessionId("test01-test02")
                    .build();
            agent.streamEvents(new UserMessage("帮我把分享的准备工作分成三条。"), context)
                    .doOnNext(event -> {
                        if (event.getType() == AgentEventType.TEXT_BLOCK_DELTA) {
                            System.out.println(((TextBlockDeltaEvent) event).getDelta());
                        }
                    })
                    .blockLast();
        }
    }
}
