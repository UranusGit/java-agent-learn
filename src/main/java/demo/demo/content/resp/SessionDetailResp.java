package demo.demo.content.resp;


import java.util.List;

public record SessionDetailResp(String sessionId, String runId, String status, List<HistoryResp> histories) {
}
