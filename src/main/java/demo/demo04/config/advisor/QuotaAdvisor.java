package demo.demo04.config.advisor;

import demo.demo04.config.exceptions.QuotaException;
import demo.demo04.service.QuotaService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientMessageAggregator;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicReference;

@Slf4j
public class QuotaAdvisor implements StreamAdvisor {
    private final QuotaService quota;

    public QuotaAdvisor(QuotaService quota) {
        this.quota = quota;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        String sessionId = request.context().get("sessionId").toString();
        String runId = request.context().get("runId").toString();

        return quota.check(sessionId)
                .flatMapMany(ok -> {
                    if (!ok) {
                        log.info("配额预检拒绝，sessionId={}", sessionId);
                        return Flux.error(new QuotaException(sessionId));
                    }
                    AtomicReference<Usage> lastUsage = new AtomicReference<>(null);
                    Flux<ChatClientResponse> inner = chain.nextStream(request)
                            .doOnNext(resp -> {
                                if (resp.chatResponse().getMetadata() != null
                                        && resp.chatResponse().getMetadata().getUsage() != null
                                        && resp.chatResponse().getMetadata().getUsage().getTotalTokens() > 0) {
                                    lastUsage.set(resp.chatResponse().getMetadata().getUsage());
                                }
                            })
                            .doOnCancel(() -> record(sessionId, runId, lastUsage.get()))
                            .doOnError(error -> record(sessionId, runId, lastUsage.get()));

                    return new ChatClientMessageAggregator().aggregateChatClientResponse(inner, resp -> {
                        Usage usage = resp.chatResponse().getMetadata() == null ?
                                null
                                : resp.chatResponse().getMetadata().getUsage();
                        record(sessionId, runId, usage);
                    });
                });
    }

    private void record(String sessionId, String runId, Usage usage) {
        quota.record(sessionId, runId,
                usage == null ? null : usage.getPromptTokens(),
                usage == null ? null : usage.getCompletionTokens());
    }

    @Override
    public String getName() {
        return "QuotaAdvisor";
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 100;
    }
}
