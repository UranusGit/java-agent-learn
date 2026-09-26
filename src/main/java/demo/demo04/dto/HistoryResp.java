package demo.demo04.dto;

import java.time.LocalDateTime;

public record HistoryResp(String id, String content, String role, LocalDateTime createTime) {
}
