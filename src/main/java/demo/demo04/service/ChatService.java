package demo.demo04.service;

import demo.demo04.config.exceptions.QuotaException;
import demo.demo04.content.RoleContent;
import demo.demo04.content.SessionStatus;
import demo.demo04.content.dto.*;
import demo.demo04.content.utils.IdUtils;
import demo.demo04.content.utils.JsonUtils;
import demo.demo04.content.utils.RedisUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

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
    public Mono<String> chat(String sessionId, String content) {
        String runId = IdUtils.createId();

        HistoriesResp histories = history.histories(sessionId);

        // 数据库中增加历史记录
        history.addHistory(sessionId, JsonUtils.json(new UserAgentEvent(content)), RoleContent.user.name());
        log.info("开始存入数据库，用户的问题");
        // 修改会话状态
        session.updateStatus(sessionId, SessionStatus.running.name(), runId);

        redis.write("已接收，开始开始生成", RoleContent.event.name(), sessionId, runId);
        // 开始冷流，往redis stream中进行写入
        doChat(sessionId, content, runId, getMessages(histories));

        return Mono.just(runId);
    }

    /**
     * 流式获取正在输出的结果
     */
    public Flux<StreamEvent> stream(String sessionId, String runId, String afterId) {
        return redis.subscribe(sessionId, runId, afterId);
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
                        || RoleContent.stop.name().equals(history.role())
                        || RoleContent.error.name().equals(history.role())
                        || RoleContent.tool.name().equals(history.role())
                        || RoleContent.tool_call.name().equals(history.role())
                )
                .map(history -> {
                    // String 转回枚举；switch 的选择器是枚举后，case 就能写常量名
                    RoleContent role = RoleContent.valueOf(history.role());
                    return switch (role) {
                        case user -> JsonUtils.getObj(history.content(), UserAgentEvent.class).toMessage();
                        case assistant -> JsonUtils.getObj(history.content(), AssistantAgentEvent.class).toMessage();
                        case stop -> JsonUtils.getObj(history.content(), StopAgentEvent.class).toMessage();
                        case error -> JsonUtils.getObj(history.content(), ErrorAgentEvent.class).toMessage();
                        case tool -> JsonUtils.getObj(history.content(), ToolAgentEvent.class).toMessage();
                        case tool_call -> JsonUtils.getObj(history.content(), ToolCallAgentEvent.class).toMessage();
                        // case event 不可能出现：上面 filter 已把 event 挡掉；
                        // 枚举 switch 表达式覆盖全部常量即视为穷尽，无需 default
                        default -> throw new IllegalStateException("event 不喂模型");
                    };
                })
                .toList();
    }

    /**
     * 开始执行方法
     */
    private void doChat(String sessionId, String content, String runId, List<Message> messages) {
        long startNanos = System.nanoTime();
        AtomicBoolean firstScreen = new AtomicBoolean(false);
        redis.sessionRunning(sessionId, runId);
        Disposable disposable = chat.prompt()
                .advisors(spec -> spec.params(Map.of("sessionId", sessionId, "runId", runId)))
                // 开流式 usage 回包
                .options(OpenAiChatOptions.builder()
                        .streamOptions(OpenAiChatOptions.StreamOptions.builder().includeUsage(true).build()))
                .toolContext(Map.of("sessionId", sessionId, "runId", runId))
                .messages(messages)
                .user(content)
                .stream()
                .chatResponse()
                .doOnNext(chunk -> {
                    if (firstScreen.compareAndSet(false, true)) {
                        log.info("首 token 延迟 {} ms，runId={}", (System.nanoTime() - startNanos) / 1_000_000, runId);
                    }
                    String text = chunk.getResult().getOutput().getText();
                    redis.write(text, RoleContent.assistant.name(), sessionId, runId);
                })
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
                // 拒绝路径 -- QuotaAdvisor 的闸门信号以 Flux.error 从管道冒出，在这里接住
                // 位置在 onerror 之外，拒绝轮的状态已有 doOnError 推成 error
                .onErrorResume(QuotaException.class, error -> {
                    redis.write("今日配额已用尽，明天再来", RoleContent.error.name(), sessionId, runId);
                    return Flux.empty();
                })
                .subscribe();

        // 添加到队列中
        redis.addRunner(sessionId, runId, disposable);
    }

    public Mono<String> getRunId(String sessionId) {
        return redis.getRunId(sessionId);
    }
}
