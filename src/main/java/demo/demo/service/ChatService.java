package demo.demo.service;

import demo.demo.content.KeyContent;
import demo.demo.content.StatusContent;
import demo.demo.content.StreamEvent;
import demo.demo.content.TypeContent;
import demo.demo.content.entity.HistoryEntity;
import demo.demo.content.resp.CreateChatResp;
import demo.demo.content.resp.HistoryResp;
import demo.demo.content.resp.SessionDetailResp;
import demo.demo.content.resp.SessionStatusResp;
import demo.demo.utils.IdUtils;
import demo.demo.utils.RedisUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.stream.StreamReceiver;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.ObjectUtils;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

@Service
@Slf4j
public class ChatService {
    private final ChatClient client;
    private final RedisUtils redis;
    private final SessionService session;
    private final HistoryService history;
    private final ReactiveRedisConnectionFactory factory;

    public ChatService(ChatClient client, RedisUtils redis, SessionService session, HistoryService history, ReactiveRedisConnectionFactory factory) {
        this.client = client;
        this.redis = redis;
        this.session = session;
        this.history = history;
        this.factory = factory;
    }

    @Transactional
    public CreateChatResp chat(String sessionId, String message) {
        // 判断 如果sessionId为空，就创建sessionId，如果有sessionId，就修改这个session的runId
        String runId = IdUtils.createId();
        if (!StringUtils.hasText(sessionId)) {
            log.info("sessionId 为空，现在开始创建会话记录");
            sessionId = session.createSession(runId, message, StatusContent.running.name());
        } else {
            session.update(sessionId, runId, StatusContent.running.name());
        }
        doChat(sessionId, runId, message);
        return new CreateChatResp(sessionId, runId, StatusContent.running.name());
    }

    private void doChat(String sessionId, String runId, String message) {
        // 获取历史记录
        List<HistoryEntity> histories = history.getHistories(sessionId);
        // 历史记录转为message
        List<Message> messages = getMessage(histories);
        // 将用户的问题插入到数据库中
        history.addHistory(runId, sessionId, message, TypeContent.user.name());

        // 开始对话流式记录
        client.prompt()
                .messages(messages)
                .user(message)
                .advisors(spec -> spec.param("sessionId", sessionId)
                        .param("runId", runId))
                .stream()
                .content()
                .doOnNext(chunk -> redis.write(sessionId, runId, chunk, TypeContent.assistant.name()))
                .doFinally(chunk -> {
                    redis.writeEnd(sessionId, runId);
                    redis.expire(sessionId, runId);
                    session.update(sessionId, runId, StatusContent.compile.name());
                })
                .timeout(Duration.ofMinutes(10))
                .onErrorResume(TimeoutException.class, error -> Flux.error(new Exception("请求超时！")))
                .subscribe();
    }

    public List<Message> getMessage(List<HistoryEntity> histories) {
        if (ObjectUtils.isEmpty(histories)) {
            return List.of();
        }

        return histories.stream().map(
                        history -> {
                            TypeContent type = TypeContent.valueOf(history.getType());
                            return switch (type) {
                                case TypeContent.user -> UserMessage.builder().text(history.getContent()).build();
                                case TypeContent.assistant -> AssistantMessage.builder().content(history.getContent()).build();
                                default -> null;
                            };
                        }
                )
                .filter(Objects::nonNull)
                .map(message -> (Message) message)
                .toList();
    }

    public Flux<StreamEvent> stream(String sessionId, String runId, String afterId) {
        String key = KeyContent.getChunkKey(sessionId, runId);
        return StreamReceiver.create(factory)
                .receive(StreamOffset.create(key, ReadOffset.from(afterId == null ? "0" : afterId)))
                .takeUntil(chunk -> KeyContent.END_KEY.equals(chunk.getValue().get("chunk")))
                .filter(chunk -> !KeyContent.END_KEY.equals(chunk.getValue().get("chunk")))
                .map(chunk -> new StreamEvent(chunk.getId().getValue(), chunk.getValue().get("chunk"), chunk.getValue().get("type")));
    }

    public SessionDetailResp session(String sessionId) {
        SessionStatusResp status = session.status(sessionId);
        List<HistoryResp> histories = history.getHistories(sessionId)
                .stream()
                .map(history -> new HistoryResp(history.getContent(), history.getType(), history.getCreateTime()))
                .toList();
        return new SessionDetailResp(sessionId, status.status(), status.runId(), histories);
    }
}
