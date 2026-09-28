package demo.demo04.content.dto;

import java.time.LocalDateTime;

public record SessionResp(String id, String title, String status, String runId, LocalDateTime createTime) {
}
