package demo.demo.content.resp;

import java.time.LocalDateTime;

public record HistoryResp(String content, String type, LocalDateTime createTime) {
}
