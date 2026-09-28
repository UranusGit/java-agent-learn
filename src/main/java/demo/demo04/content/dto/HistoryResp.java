package demo.demo04.content.dto;

import java.time.LocalDateTime;

public record HistoryResp(String id, String content, String role, LocalDateTime createTime) {
}
