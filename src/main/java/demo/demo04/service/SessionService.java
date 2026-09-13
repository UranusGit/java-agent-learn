package demo.demo04.service;

import org.apache.logging.log4j.util.Strings;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class SessionService {
    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<String, List<SessionMessage>> history = new HashMap<>();

    public Session create(String id, String title) {
        Session session = new Session(id, Strings.isBlank(title) ? "新会话" : title, System.currentTimeMillis());
        sessions.put(id, session);
        history.put(id, new CopyOnWriteArrayList<>());
        return session;
    }

    public List<Session> list() {
        return new ArrayList<>();
    }

    public Optional<Session> find(String id) {
        return Optional.ofNullable(sessions.get(id));
    }

    public void delete(String id) {
        sessions.remove(id);
        history.remove(id);
    }

    public void appendMessage(String sessionId, String role, String content) {
        history.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>())
                .add(new SessionMessage(System.currentTimeMillis(), role, content));
    }

    public List<SessionMessage> messages(String sessionId, String before, int limit) {
        long beforeTime = before == null ? Long.MAX_VALUE : Long.parseLong(before);
        return history.getOrDefault(sessionId, List.of())
                .stream()
                .filter(m -> m.time() < beforeTime)
                .sorted((a, b) -> Long.compare(b.time(), a.time()))
                .limit(limit)
                .toList();
    }

    public String createId() {
        return UUID.randomUUID().toString();
    }

    public record Session(String id, String title, long createAt) {

    }

    public record SessionMessage(long time, String role, String content) {

    }
}
