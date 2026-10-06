package demo.demo05.platform.controller;

import demo.demo05.platform.common.content.req.CreateRobotReq;
import demo.demo05.platform.common.content.req.RobotsReq;
import demo.demo05.platform.common.content.resp.RobotDetailResp;
import demo.demo05.platform.common.content.resp.RobotsResp;
import demo.demo05.platform.service.RobotService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/demo05/platform")
public class RobotController {
    private final RobotService service;

    public RobotController(RobotService service) {
        this.service = service;
    }

    @PostMapping("robot")
    public ResponseEntity<String> create(@RequestBody CreateRobotReq req) {
        return ResponseEntity.ok(service.createRobe(req.name(), req.prompt(), req.modelId()));
    }

    @GetMapping("/robots")
    public ResponseEntity<RobotsResp> robots(@RequestBody RobotsReq req) {
        return ResponseEntity.ok(service.robots(req.page(), req.count()));
    }

    @GetMapping("/robot")
    public ResponseEntity<RobotDetailResp> robot(String robotId) {
        return ResponseEntity.ok(service.robot(robotId));
    }
}
