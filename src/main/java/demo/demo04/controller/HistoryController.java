package demo.demo04.controller;

import demo.demo04.content.dto.HistoriesResp;
import demo.demo04.content.dto.Result;
import demo.demo04.service.HistoryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping({"demo04/history"})
public class HistoryController {
    private final HistoryService service;

    public HistoryController(HistoryService service) {
        this.service = service;
    }

    @GetMapping
    public Result<HistoriesResp> histories(String sessionId) {
        return Result.success(service.histories(sessionId));
    }
}
