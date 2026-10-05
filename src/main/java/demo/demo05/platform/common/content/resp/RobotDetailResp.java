package demo.demo05.platform.common.content.resp;

import java.time.LocalDateTime;

public record RobotDetailResp(String id, String name, String prompt, LocalDateTime createTime) {
}
