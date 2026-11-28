package test.test05.test07.tools;


import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;

import java.util.Map;

@Slf4j
public class TenantOrderTool {
    private static final Map<String, String> ORDER_STATS = Map.of(
            "t-1001", "本月订单 12 笔，总金额 3456.00 元",
            "t-2002", "本月订单 5 笔，总金额 990.00 元");

    @Tool(description = "查询当前租户本月的订单统计，订单数与总金额")
    public String tenantOrderSummary(ToolContext context) {
        String tenantId = String.valueOf(context.getContext().get("tenantId"));
        String stats = ORDER_STATS.getOrDefault(tenantId, "本月无订单");
        log.info("【工具】用户={}，执行订单查询，结果={}", tenantId, stats);
        return "租户 " + tenantId + " " + stats;
    }
}
