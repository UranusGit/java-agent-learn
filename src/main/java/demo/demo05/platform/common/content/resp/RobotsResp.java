package demo.demo05.platform.common.content.resp;

import java.util.List;

public record RobotsResp(List<RobotResp> robots, int page, int count, int total) {
}
