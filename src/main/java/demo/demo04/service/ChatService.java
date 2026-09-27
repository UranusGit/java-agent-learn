package demo.demo04.service;

import demo.demo04.content.RoleContent;
import demo.demo04.content.SessionStatus;
import demo.demo04.dto.AgentEvent;
import demo.demo04.dto.HistoriesResp;
import demo.demo04.utils.IdUtils;
import demo.demo04.utils.JsonUtils;
import demo.demo04.utils.RedisUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class ChatService {

    private final SessionService session;
    private final HistoryService history;
    private final ChatClient chat;
    private final RedisUtils redis;

    public ChatService(SessionService session, HistoryService history, ChatClient chat, RedisUtils redis) {
        this.session = session;
        this.history = history;
        this.chat = chat;
        this.redis = redis;
    }

    /**
     * 使用冷流获取最终的信息
     */
    public String chat(String sessionId, String content) {
        String runId = IdUtils.createId();

        HistoriesResp histories = history.histories(sessionId);

        // 数据库中增加历史记录
        history.addHistory(sessionId, content, RoleContent.user.name());
        log.info("开始存入数据库，用户的问题");
        // 修改会话状态
        session.updateStatus(sessionId, SessionStatus.running.name(), runId);

        // 开始冷流，往redis stream中进行写入
        doChat(sessionId, content, runId, getMessages(histories));

        return runId;
    }

    /**
     * 流式获取正在输出的结果
     */
    public Flux<AgentEvent> stream(String sessionId, String runId) {
        return redis.subscribe(sessionId, runId);
    }

    public String stop(String sessionId, String runId) {
        redis.stopRunner(sessionId, runId);
        return runId;
    }

    private List<Message> getMessages(HistoriesResp histories) {
        return histories.histories()
                .stream()
                .filter(history -> RoleContent.user.name().equals(history.role())
                        || RoleContent.assistant.name().equals(history.role())
                        || RoleContent.tool.name().equals(history.role())
                        || RoleContent.tool_call.name().equals(history.role())
                )
                .map(history -> {
                    if (RoleContent.tool.name().equals(history.role())) {
                        return ToolResponseMessage.builder()
                                .responses(JsonUtils.getObj(history.content(), new TypeReference<>() {
                                }))
                                .build();
                    } else if (RoleContent.user.name().equals(history.role())) {
                        return UserMessage.builder()
                                .text(history.content())
                                .build();
                    } else if (RoleContent.tool_call.name().equals(history.role())) {
                        return AssistantMessage.builder()
                                .toolCalls(JsonUtils.getObj(history.content(), new TypeReference<>() {
                                }))
                                .build();
                    } else {
                        return (Message) AssistantMessage.builder()
                                .content(history.content())
                                .build();
                    }
                })
                .toList();
    }

    /**
     * 开始执行方法
     */
    private void doChat(String sessionId, String content, String runId, List<Message> messages) {
        Disposable disposable = chat.prompt()
                .advisors(spec -> spec.param("sessionId", sessionId))
                .toolContext(Map.of("sessionId", sessionId, "runId", runId))
                .messages(messages)
                .user(content)
                .stream()
                .content()
                .doOnNext(chunk -> redis.write(chunk, RoleContent.assistant.name(), sessionId, runId))
                .doOnCancel(() -> {
                    // 修改会话状态
                    session.updateStatus(sessionId, SessionStatus.stop.name(), "");
                })
                .doOnComplete(() -> {
                    // 修改会话状态
                    session.updateStatus(sessionId, SessionStatus.compile.name(), "");
                })
                .doOnError(error -> {
                    // 修改会话状态
                    session.updateStatus(sessionId, SessionStatus.error.name(), "");
                })
                .doFinally(signal -> {
                    // 写入结束标记
                    redis.writeEnd(sessionId, runId);
                    // 移除句柄
                    redis.removeRunner(sessionId, runId);
                })
                .subscribe();

        // 添加到队列中
        redis.addRunner(sessionId, runId, disposable);
    }
}
