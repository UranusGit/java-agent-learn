package test.test04.test01;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import test.test04.utils.AgentUtils;

import java.io.IOException;
import java.time.Duration;

/**
 * 开始第一个智能体
 */
public class Test01 {
    public static void main(String[] args) throws IOException {
        HarnessAgent agent = AgentUtils.getAgent();
        RuntimeContext context = RuntimeContext.builder()
                .userId("test01-user01")
                .sessionId("test01-session01")
                .build();
        Msg resp = agent.call(new UserMessage("我刚刚问了什么"), context).block(Duration.ofSeconds(150));
        System.out.println(resp.getTextContent());
    }
}
