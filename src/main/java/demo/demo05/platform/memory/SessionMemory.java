package demo.demo05.platform.memory;

import org.springframework.stereotype.Component;

@Component
public class SessionMemory {
    public String conversationId(String businessLine, String sessionId) {
        return businessLine + ":" + sessionId;
    }
}
