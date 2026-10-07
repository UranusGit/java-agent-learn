package demo.demo05.platform.common.content.content;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class TimeContent {
    @Value("${platform.chat.timeout}")
    private int CHAT_TIMEOUT;

    public int getChatTimeout() {
        return CHAT_TIMEOUT;
    }

    public int getTokenExpireTime() {
        return CHAT_TIMEOUT * 10;
    }

    public int getTokenCacheExpireTime() {
        return getTokenExpireTime() - getChatTimeout();
    }
}
