package demo.demo04.dto;

import java.util.List;

public record HistoriesResp(String sessionId, List<HistoryResp> histories) {
}
