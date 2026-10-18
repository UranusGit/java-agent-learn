package test.test02.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;
import test.test02.content.ToolHubDefinition;
import test.test02.exchange.ToolExecuteRequest;
import test.test02.service.ToolsService;

import java.util.List;

@RestController
@RequestMapping("/test02/tools")
public class ToolsController {
    private final ToolsService service;

    public ToolsController(ToolsService service) {
        this.service = service;
    }

    @GetMapping
    public Mono<ResponseEntity<List<ToolHubDefinition>>> tools() {
        return Mono.just(ResponseEntity.ok(service.tools()));
    }

    @PostMapping("/execute")
    public ResponseEntity<String> execute(@RequestBody ToolExecuteRequest req) {
        return ResponseEntity.ok(service.execute(req.name(), req.input()));
    }
}
