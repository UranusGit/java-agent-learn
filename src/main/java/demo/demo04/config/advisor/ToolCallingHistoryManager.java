package demo.demo04.config.advisor;

import demo.demo04.content.RoleContent;
import demo.demo04.content.dto.ToolAgentEvent;
import demo.demo04.content.dto.ToolCallAgentEvent;
import demo.demo04.content.utils.JsonUtils;
import demo.demo04.content.utils.RedisUtils;
import demo.demo04.service.HistoryService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
@Slf4j
public class ToolCallingHistoryManager implements ToolCallingManager {
    private final ToolCallingManager manager;
    private final RedisUtils redis;
    private final HistoryService history;

    public ToolCallingHistoryManager(RedisUtils redis, HistoryService history) {
        this.redis = redis;
        this.history = history;
        this.manager = DefaultToolCallingManager.builder().build();
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
        return manager.resolveToolDefinitions(chatOptions);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {

        Map<String, Object> map = getValue(prompt);
        String runId = map.get("runId").toString();
        String sessionId = map.get("sessionId").toString();

        sendEvent("开始调用工具", RoleContent.event.name(), sessionId, runId);

        // 存"工具调用请求"意图（请求侧）——与下面的 tool 结果靠 id 配对
        List<AssistantMessage.ToolCall> calls = chatResponse.getResult().getOutput().getToolCalls();
        sendEvent(JsonUtils.json(new ToolCallAgentEvent(calls)), RoleContent.tool_call.name(), sessionId, runId);

        ToolExecutionResult toolExecutionResult = manager.executeToolCalls(prompt, chatResponse);

        // 只取末尾本轮新产生的 ToolResponseMessage，
        //   不再 for 全量遍历 conversationHistory（多轮循环时会重复入库旧结果）
        if (toolExecutionResult.conversationHistory().getLast() instanceof ToolResponseMessage resp) {
            sendEvent(JsonUtils.json(new ToolAgentEvent(resp.getResponses())), RoleContent.tool.name(), sessionId, runId);
        }
        return toolExecutionResult;
    }

    private void sendEvent(String content, String role, String sessionId, String runId) {
        redis.write(content, role, sessionId, runId);
        history.addHistory(sessionId, content, role);
    }

    private Map<String, Object> getValue(Prompt prompt) {
        if (prompt.getOptions() instanceof ToolCallingChatOptions opts) {
            return opts.getToolContext();
        }
        return Map.of();
    }
}
