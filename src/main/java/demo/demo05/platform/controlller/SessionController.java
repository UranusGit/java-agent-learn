package demo.demo05.platform.controlller;

import demo.demo05.platform.common.content.resp.SessionDetail;
import demo.demo05.platform.common.content.resp.SessionsResp;
import demo.demo05.platform.service.SessionService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo05/platform")
public class SessionController {
    private final SessionService service;

    public SessionController(SessionService service) {
        this.service = service;
    }

    @GetMapping("/sessions")
    public ResponseEntity<SessionsResp> sessions(String robotId) {
        return ResponseEntity.ok()
                .body(service.sessions(robotId));
    }

    @GetMapping("/session")
    public ResponseEntity<SessionDetail> getSession(String robotId, String sessionId) {
        return ResponseEntity.ok(service.getSession(robotId, sessionId));
    }
}
