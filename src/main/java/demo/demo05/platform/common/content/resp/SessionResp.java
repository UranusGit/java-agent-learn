package demo.demo05.platform.common.content.resp;

import java.time.LocalDateTime;

public record SessionResp(String id, String title, LocalDateTime createTime) {
}
