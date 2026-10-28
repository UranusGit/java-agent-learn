package test.test04.test01;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import lombok.extern.slf4j.Slf4j;
import test.test04.utils.AgentUtils;

/**
 * 流式输出与多轮记忆
 */
@Slf4j
public class Test02 {
    public static void main(String[] args) throws InterruptedException {
        HarnessAgent agent = AgentUtils.getAgent();
        RuntimeContext context = AgentUtils.getContext("test02");
        agent.streamEvents(new UserMessage("我刚刚问了什么"), context)
                .doOnNext(event -> {
                    if (event instanceof TextBlockDeltaEvent deltaEvent) {
                        System.out.println(deltaEvent.getDelta());
                    }
                })
                .blockLast();
        agent.close();
    }
}
