package test.test15.chat.common.dto;


import com.fasterxml.jackson.annotation.JsonPropertyDescription;

public record TicketClassification(
        @JsonPropertyDescription("工单分类：REFUND 退款/BILLING 计费/TECH 技术故障/OTHER 其他")
        String category,
        @JsonPropertyDescription("优先级：P0 紧急/P1 高/P2 普通")
        String priority,
        @JsonPropertyDescription("一句话摘要，不超过 30 字")
        String summary
) {
}
