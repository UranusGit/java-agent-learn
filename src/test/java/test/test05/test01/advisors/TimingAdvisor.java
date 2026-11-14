package test.test05.test01.advisors;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

public class TimingAdvisor implements CallAdvisor {
    private final String label;
    private final int order;

    public TimingAdvisor(String label, int order) {
        this.label = label;
        this.order = order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        System.out.println("[" + label + "] 进站");
        long start = System.nanoTime();
        ChatClientResponse response = chain.nextCall(request);
        System.out.println("[" + label + "] 出站，本站耗时：" + (System.nanoTime() - start) / 1_000_000 + " ms");
        return response;
    }

    @Override
    public String getName() {
        return label;
    }

    @Override
    public int getOrder() {
        return order;
    }
}
