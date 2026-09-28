package demo.demo04.content.dto;

import java.util.List;

public record HistoriesResp(String sessionId, List<HistoryResp> histories) {
}
