package demo.demo.controller;

import demo.demo.content.Result;
import demo.demo.content.resp.SessionResp;
import demo.demo.content.resp.SessionStatusResp;
import demo.demo.service.SessionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/session")
public class SessionController {
    private final SessionService service;

    public SessionController(SessionService service) {
        this.service = service;
    }

    @GetMapping("/list")
    public Result<List<SessionResp>> sessions() {
        return Result.success(service.sessions());
    }

    @GetMapping
    public Result<SessionStatusResp> status(String sessionId) {
        return Result.success(service.status(sessionId));
    }
}
