package test.test04.test;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import test.test04.utils.AgentUtils;

/**
 * 第一个智能体
 */
public class Test01 {
    public static void main(String[] args) {
        try (HarnessAgent agent = AgentUtils.build()) {
            RuntimeContext context = RuntimeContext.builder()
                    .userId("test-user01")
                    .sessionId("session-test01")
                    .build();
            Msg msg = agent.call(new UserMessage("文档不是应该生成到对应的workspace下面吗，为什么放到根目录下面了"), context)
                    .doOnNext(System.out::println).block();
            System.out.println(msg.getTextContent());
        }
    }
}
