package test.test04.utils;

import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;

import java.io.IOException;

public class AgentUtils {
    private final static OpenAIChatModel model;

    static {
        try {
            model = OpenAIChatModel.builder()
                    .baseUrl(DotEnvUtils.load().get("DEEPSEEK_HOST"))
                    .apiKey(DotEnvUtils.load().get("DEEPSEEK_API_KEY"))
                    .modelName("deepseek-v4-flash")
                    .stream(true)
                    .build();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private final static HarnessAgent.Builder deepseek = HarnessAgent.builder()
            .name("deepseek-flash")
            .agentId("deepseek")
            .model(model)
            .stateStore(new InMemoryAgentStateStore())
            .sysPrompt("你是一个做笔记的助手。")
            .workspace(".workspace");

    public static HarnessAgent build() {
        return deepseek.build();
    }
}
