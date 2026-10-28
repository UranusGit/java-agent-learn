package test.test04.utils;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

public class AgentUtils {
    private static Map<String, String> envs;

    static {
        try {
            envs = DotEnvUtils.load();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static OpenAIChatModel getModel() {
        return OpenAIChatModel.builder()
                .baseUrl(envs.get("DEEPSEEK_HOST"))
                .modelName(envs.get("DEEPSEEK_MODEL"))
                .apiKey(envs.get("DEEPSEEK_API_KEY"))
                .stream(true)
                .build();
    }

    public static HarnessAgent getAgent() {
        return HarnessAgent.builder()
                .name("deepseek-agent")
                .agentId("deepseek-agent")
                .sysPrompt("你是一个帮助用户做笔记的助手。")
                .model(getModel())
                .workspace(Path.of(".workspace"))
                .build();
    }

    public static RuntimeContext getContext(String name) {
        return RuntimeContext.builder()
                .userId(name + "-user")
                .sessionId(name + "-session")
                .build();
    }
}
