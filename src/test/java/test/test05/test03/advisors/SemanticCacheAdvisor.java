package test.test05.test03.advisors;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.core.Ordered;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 语义缓存命中省钱——同题只花一次模型的钱
 * 命中：短路返回缓存答案，chain.nextCall 不调——模型与内层 Advisor 全部跳过（§3.1 短路机制）；
 * 未命中：放行走完整链，回程把新答案回填缓存，下一次同题就命中。
 */
@Slf4j
public class SemanticCacheAdvisor implements CallAdvisor {
    private static final Map<String, ChatClientResponse> cache = new ConcurrentHashMap<>();

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        String question = request.prompt()
                .getUserMessage()
                .getText();

        return cache.computeIfAbsent(question, key -> {
            log.info("开始获取结果：{}", key);
            ChatClientResponse response = chain.nextCall(request);
            System.out.println("response = " + response);
            return response;
        });
    }

    @Override
    public String getName() {
        return "SemanticCacheAdvisor";
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 100;
    }
}
