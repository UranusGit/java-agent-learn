package test.test05.test05.config;

import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;

@Repository
public class RedisMemoryRepository implements ChatMemoryRepository {
    private final String CONV_KEY_PREFIX = "mem:conv";

    private final StringRedisTemplate redis;
    private final MessageMapCodec codec;

    public RedisMemoryRepository(StringRedisTemplate redis, MessageMapCodec codec) {
        this.redis = redis;
        this.codec = codec;
    }

    @Override
    public List<String> findConversationIds() {
        List<String> ids = new ArrayList<>();
        try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions()
                .match(CONV_KEY_PREFIX + "*")
                .count(100)
                .build())) {
            while (cursor.hasNext()) {
                ids.add(cursor.next().substring(CONV_KEY_PREFIX.length()));
            }

        }
        return ids.stream().distinct().sorted().toList();
    }

    @Override
    public List<Message> findByConversationId(String conversationId) {
        String json = redis.opsForValue().get(CONV_KEY_PREFIX + conversationId);
        return json == null ? List.of() : codec.read(json);
    }

    @Override
    public void saveAll(String conversationId, List<Message> messages) {
        redis.opsForValue().set(CONV_KEY_PREFIX + conversationId, codec.write(messages));
    }

    @Override
    public void deleteByConversationId(String conversationId) {
        redis.delete(CONV_KEY_PREFIX + conversationId);
    }
}
