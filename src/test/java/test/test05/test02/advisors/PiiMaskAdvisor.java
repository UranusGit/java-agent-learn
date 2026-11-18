package test.test05.test02.advisors;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 入站个人信息脱敏
 */
public class PiiMaskAdvisor implements CallAdvisor {
    // 18 位身份证（17 位数字 + 数字或 X）与 11 位手机号（1 开头、第二位 3-9）
    private static final Pattern ID_CARD = Pattern.compile("\\d{17}[\\dXx]");
    private static final Pattern PHONE = Pattern.compile("1[3-9]\\d{9}");
    private final int order;

    public PiiMaskAdvisor(int order) {
        this.order = order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        List<Message> instructions = new ArrayList<>();
        for (Message message : request.prompt().getInstructions()) {
            if (message instanceof UserMessage msg) {
                instructions.add(new UserMessage(mask(msg.getText())));
            } else {
                instructions.add(message);
            }
        }

        return chain.nextCall(request.mutate()
                .prompt(Prompt.builder()
                        .messages(instructions)
                        .chatOptions(request.prompt().getOptions()).build())
                .build());
    }

    private String mask(String text) {
        if (text == null) {
            return null;
        }

        text = ID_CARD.matcher(text)
                .replaceAll(m -> m.group().substring(0, 6) + "**********" + m.group().substring(14));
        text = PHONE.matcher(text)
                .replaceAll(m -> m.group().substring(0, 3) + "*****" + m.group().substring(7));
        return text;
    }

    @Override
    public String getName() {
        return "PiiMaskAdvisor";
    }

    @Override
    public int getOrder() {
        return order;
    }
}
