package demo.demo04.controller;

import demo.demo04.service.SessionService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Objects;

@RestController
@RequestMapping("/deno04/sessions")
public class SessionController {
    private final SessionService sessions;

    public SessionController(SessionService sessions) {
        this.sessions = sessions;
    }

    public record CreateSessionRequest(String title) {

    }

    @PostMapping
    public SessionService.Session create(@RequestBody(required = false) CreateSessionRequest req) {
        return sessions.create(sessions.createId(), Objects.isNull(req) ? null : req.title());
    }

    @GetMapping
    public List<SessionService.Session> list() {
        return sessions.list();
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable("id") String id) {
        sessions.delete(id);
    }

    // 历史分页
    public record MessagePage(List<SessionService.SessionMessage> items, String nextCurse) {

    }

    @GetMapping("/{id}/messages")
    public MessagePage messages(@PathVariable("id") String id,
                                @RequestParam(required = false) String before,
                                @RequestParam(defaultValue = "20") int limit) {
        List<SessionService.SessionMessage> items = sessions.messages(id, before, limit);
        String nextCursor = items.isEmpty() ? null : String.valueOf(items.get(items.size() - 1).time());
        return new MessagePage(items, nextCursor);

    }

}
