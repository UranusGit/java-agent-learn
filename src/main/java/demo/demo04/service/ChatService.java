package demo.demo04.service;

import demo.demo04.event.*;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class ChatService {
    private static final String SYSTEM_PROMPT = "你是企业内部知识助手，用中文简洁、准确地回答用户问题。";
    private final ChatClient client;
    private final SessionService sessions;

    public ChatService(ChatClient client, SessionService sessions) {
        this.client = client;
        this.sessions = sessions;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(String sessionId, String message) {
        if (sessions.find(sessionId).isEmpty()) {
            sessions.create(sessionId, null);
        }
        sessions.appendMessage(sessionId, "user", message);

        AtomicLong seq = new AtomicLong(0);
        String roundId = "r-" + UUID.randomUUID().toString().substring(0, 8);

        AtomicReference<StringBuilder> answer = new AtomicReference<>(new StringBuilder());
        return client.prompt()
                .system(SYSTEM_PROMPT)
                .user(message)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sessionId))
                .stream()
                .content()
                .filter(text -> !text.isEmpty())
                .map(text -> {
                    answer.get().append(text);
                    return wrap(new Token(seq.incrementAndGet(),
                            System.currentTimeMillis(), text));
                })
                .concatWith(Mono.defer(() -> {
                    sessions.appendMessage(sessionId, "assistant", answer.get().toString());
                    return Mono.just(wrap(
                                    new RoundEnd(
                                            seq.incrementAndGet(),
                                            System.currentTimeMillis(),
                                            roundId,
                                            new TokenUsage(0, 0),
                                            "stop")
                            )
                    );
                }))
                .onErrorResume(e -> Mono.just(
                                wrap(
                                        new ErrorEvent(
                                                seq.incrementAndGet(),
                                                System.currentTimeMillis(),
                                                "AGENT_ERROR",
                                                String.valueOf(e.getMessage()),
                                                true
                                        )
                                )
                        )
                );
    }

    private ServerSentEvent<AgentEvent> wrap(AgentEvent event) {
        return ServerSentEvent.<AgentEvent>builder(event)
                .id(String.valueOf(event.id()))
                .build();
    }
}
