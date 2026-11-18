package test.test05.test02.advisors;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

/**
 * 影子短路器：测试链的"模型替身"——排在最内层，请求真到它手里时本该调模型，
 * 它却不调 chain.nextCall 直接短路，把"模型将要看到的最终用户输入"原样回显。
 * 用它跑链 = 全程无网络调用、输出逐字确定；生产环境没有这个类——去掉它，请求才真正到达模型。
 */
public class EchoStubAdvisor implements CallAdvisor {
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        String userMsg = request.prompt().getUserMessage().getText();
        System.out.println("[影子短路|order=" + 800 + "] 去程：短路--回显最终输入，模型未被调用");
        String echoed = "[影子短路] 模型未被调用，模型将看到的最终用户输入：" + userMsg;
        ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage(echoed))));

        /*
         * 如果使用[REQ]开始，才会进行真实的模型调用，如果使用其他开头，就短路直接返回
         */
        if (userMsg.startsWith("[REQ]")) {
            Prompt prompt = request.prompt().mutate().content(userMsg.replace("[REQ]", ""))
                    .build();
            return chain.nextCall(request.mutate().prompt(prompt)
                    .build());
        } else {
            return ChatClientResponse.builder()
                    .chatResponse(response)
                    .context(request.context())
                    .build();
        }
    }

    @Override
    public String getName() {
        return "EchoStubAdvisor";
    }

    @Override
    public int getOrder() {
        return 800;
    }
}
