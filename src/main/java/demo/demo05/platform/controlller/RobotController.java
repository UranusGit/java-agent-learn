package demo.demo05.platform.controlller;

import demo.demo05.platform.common.content.resp.RobotDetailResp;
import demo.demo05.platform.common.content.resp.RobotsResp;
import demo.demo05.platform.service.RobotService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo05/platform")
public class RobotController {
    private final RobotService service;

    public RobotController(RobotService service) {
        this.service = service;
    }

    @GetMapping("/robots")
    public ResponseEntity<RobotsResp> robots() {
        return ResponseEntity.ok(service.robots());
    }

    @GetMapping("/robot")
    public ResponseEntity<RobotDetailResp> robot(String robotId) {
        return ResponseEntity.ok(service.robot(robotId));
    }
}
