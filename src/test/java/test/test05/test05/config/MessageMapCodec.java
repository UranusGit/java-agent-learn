package test.test05.test05.config;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
public class MessageMapCodec {
    private final ObjectMapper mapper;

    public MessageMapCodec(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public List<Message> read(String json) {
        List<Map<String, Object>> maps = mapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {
        });

        List<Message> messages = new ArrayList<>();

        for (Map<String, Object> map : maps) {
            messages.add(fromMap(map));
        }
        return messages;
    }

    private Message fromMap(Map<String, Object> map) {
        String content = String.valueOf(map.get("content"));
        Map<String, Object> metadata = map.get("metadata") == null ?
                Map.of() : (Map<String, Object>) map.get("metadata");
        return switch (MessageType.valueOf(String.valueOf(map.get("type")).toUpperCase(Locale.ROOT))) {
            case MessageType.USER -> UserMessage.builder().text(content).metadata(metadata).build();
            case SYSTEM -> SystemMessage.builder().text(content).metadata(metadata).build();
            case TOOL, ASSISTANT -> AssistantMessage.builder().content(content).properties(metadata).build();
        };
    }

    public String write(List<Message> messages) {
        List<Map<String, Object>> maps = new ArrayList<>();
        for (Message message : messages) {
            maps.add(toMap(message));
        }
        return mapper.writeValueAsString(maps);
    }

    private Map<String, Object> toMap(Message message) {
        Map<String, Object> map = new HashMap<>();
        map.put("type", message.getMessageType().getValue());
        map.put("content", message.getText());
        map.put("metadata", message.getMetadata() == null ? Map.of() : message.getMetadata());
        return map;
    }
}
