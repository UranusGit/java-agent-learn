package test.test05.test07.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;

@Slf4j
public class ApprovalGateToolCallingManager implements ToolCallingManager {
    public static Set<String> set = new ConcurrentSkipListSet<>();
    private final ToolCallingManager delegate;

    public ApprovalGateToolCallingManager(ToolCallingManager delegate) {
        this.delegate = delegate;
    }

    public static void approval(String tool) {
        set.add(tool);
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
        return delegate.resolveToolDefinitions(options);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
        log.info("prompt {}", prompt);
        log.info("response {}", response);
        AssistantMessage message = response.getResult().getOutput();
        for (AssistantMessage.ToolCall call : message.getToolCalls()) {
            if (set.contains(call.name())) {
                System.out.println("call.name() = " + call.name());
                continue;
            }
            return rejectWithMessage(prompt, response, call,
                    "工具" + call.name() + " 属于高危操作，当前处于审批状态，尚未执行。请告知用户：请求已进入审批流程，管理员批准后重新发起即可。");
        }

        return delegate.executeToolCalls(prompt, response);
    }

    private ToolExecutionResult rejectWithMessage(Prompt prompt, ChatResponse response, AssistantMessage.ToolCall tool, String message) {
        AssistantMessage assistant = response.getResult().getOutput();
        ToolResponseMessage rejection = ToolResponseMessage.builder()
                .responses(List.of(
                        new ToolResponseMessage.ToolResponse(tool.id(), tool.name(), message)
                )).build();

        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(assistant);
        history.add(rejection);

        return ToolExecutionResult.builder()
                .conversationHistory(history)
                .returnDirect(false)
                .build();
    }
}
