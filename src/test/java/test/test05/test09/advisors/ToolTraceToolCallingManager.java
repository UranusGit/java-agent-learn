package test.test05.test09.advisors;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;

public class ToolTraceToolCallingManager implements ToolCallingManager {
    private final ToolCallingManager delegate;

    public ToolTraceToolCallingManager(ToolCallingManager delegate) {
        this.delegate = delegate;
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
        return delegate.resolveToolDefinitions(options);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
        // 归属测试：一次 executeToolCalls 可能收到 1 个调用(串行)或多个调用(并行) == 逐条打印
        response.getResults().stream()
                .map(Generation::getOutput)
                .flatMap(output -> output.getToolCalls().stream())
                .forEach(call -> System.out.println(call.id() + " : " + call.name() + " : " + call.arguments()));
        return delegate.executeToolCalls(prompt, response);
    }
}
