package demo.demo04.controller;

import demo.demo04.content.dto.*;
import demo.demo04.service.SessionService;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/demo04/sessions")
public class SessionController {
    private final SessionService service;

    public SessionController(SessionService service) {
        this.service = service;
    }

    @GetMapping
    public Result<List<SessionResp>> sessions() {
        List<SessionResp> sessions = service.getSessions();
        return Result.success(sessions);
    }

    @PostMapping
    public Result<String> session(@RequestBody SessionReq req) {
        System.out.println(req.title());
        return Result.success(service.createSession(req.title()));
    }

    @GetMapping("/status")
    public Result<SessionStatusResp> getSessionStatus(@RequestParam String sessionId) {
        return Result.success(service.getSessionStatus(sessionId));
    }

    @PostMapping("/rename")
    public Result<String> sessionRename(@RequestBody SessionRenameReq req) {
        System.out.println("req = " + req);
        return Result.success(service.updateTitle(req.id(), req.title()));
    }
}
