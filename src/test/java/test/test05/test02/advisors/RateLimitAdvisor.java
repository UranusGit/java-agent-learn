package test.test05.test02.advisors;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 场景三：按用户限流——同一用户在时间窗口内超过 N 次即短路，超限请求零模型成本。
 * 固定窗口计数（每用户一个窗口起点 + 计数）；生产可换滑动窗口/令牌桶，链上位置不变。
 */
public class RateLimitAdvisor implements CallAdvisor {
    public static final String USER_ID_KEY = "userId";
    private static final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final int order;
    private final int limit;

    public RateLimitAdvisor(int order, int limit) {
        this.order = order;
        this.limit = limit;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        String userId = String.valueOf(request.context().get(USER_ID_KEY));
        Window window = windows.compute(userId, (key, value) -> {
            long start = System.currentTimeMillis();
            if (value == null) {
                return new Window(start, 1);
            }
            return new Window(value.start(), value.count() + 1);
        });

        // 如果超过配额上限，就返回
        if (window.count() > limit) {
            ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage("已经达到配额上限！"))));
            return ChatClientResponse.builder()
                    .chatResponse(response)
                    .context(request.context())
                    .build();

        }
        return chain.nextCall(request);
    }

    @Override
    public String getName() {
        return "RateLimitAdvisor";
    }

    @Override
    public int getOrder() {
        return order;
    }

    private record Window(long start, int count) {
    }
}
