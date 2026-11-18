package test.test05.test02.advisors;


import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

/**
 * 检查敏感敏感词，如果符合敏感词就直接返回固定的报错格式
 */
public class ComplianceGateAdvisor implements CallAdvisor {
    private final int order;
    private final List<String> bannerWords;
    private final String rejection;

    public ComplianceGateAdvisor(String rejection, List<String> bannerWords, int order) {
        this.order = order;
        this.bannerWords = bannerWords;
        this.rejection = rejection;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        String message = request.prompt().getContents();
        for (String word : bannerWords) {
            if (message.contains(word)) {
                System.out.println("【合规检查|order= " + order + " 】去程：命中敏感词 【" + word + "】--短路");
                ChatResponse response = new ChatResponse(
                        List.of(new Generation(AssistantMessage.builder()
                                .content(rejection).build()))
                );
                return ChatClientResponse.builder()
                        .chatResponse(response)
                        .context(request.context())
                        .build();
            }
        }
        System.out.println("未命中敏感词，放行！");
        return chain.nextCall(request);
    }

    @Override
    public String getName() {
        return "ComplianceGateAdvisor";
    }

    @Override
    public int getOrder() {
        return order;
    }
}
