package test.test05.test03.advisors;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.time.Duration;
import java.util.List;

@Slf4j
public class FixedWindowRateLimitAdvisor implements CallAdvisor {
    private static final long windows = Duration.ofSeconds(60).toMillis();
    private static final int limit = 2;
    private long start = System.currentTimeMillis();
    private int allow = 0;

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        long now = System.currentTimeMillis();
        if (now - start > windows) {
            start = now;
            allow = 0;
        }
        if (allow >= limit) {
            log.info("【RateLimit|order=10】超限，短路返回固定文案（模型零调用）");
            return ChatClientResponse.builder()
                    .chatResponse(ChatResponse.builder().generations(List.of(new Generation(new AssistantMessage("已经限流了！")))).build())
                    .context(request.context())
                    .build();
        }
        allow++;
        log.info("【RateLimit|order=10】放行（本窗口已经放行 {}/{}）", allow, limit);
        return chain.nextCall(request);
    }

    @Override
    public String getName() {
        return "FixedWindowRateLimitAdvisor";
    }

    @Override
    public int getOrder() {
        return 10;
    }
}
