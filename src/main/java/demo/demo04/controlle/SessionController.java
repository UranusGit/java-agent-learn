package demo.demo04.controlle;

import demo.demo04.dto.Result;
import demo.demo04.dto.SessionResp;
import demo.demo04.service.SessionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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
}
