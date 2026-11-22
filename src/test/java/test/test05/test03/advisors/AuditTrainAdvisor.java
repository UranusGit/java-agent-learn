package test.test05.test03.advisors;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

@Slf4j
public class AuditTrainAdvisor implements CallAdvisor {
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        log.info("【Audit|order=600】去程：请求登记审计");
        ChatClientResponse res = chain.nextCall(request);
        log.info("【Audit|order=600】回程：答案落审计留痕");
        return res;
    }

    @Override
    public String getName() {
        return "AuditTrainAdvisor";
    }

    @Override
    public int getOrder() {
        return 600;
    }
}
