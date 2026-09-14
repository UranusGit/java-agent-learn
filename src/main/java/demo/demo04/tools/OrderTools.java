package demo.demo04.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class OrderTools {
    @Tool(name = "query_order", description = "按订单号查询订单金额与状态")
    public OrderInfo queryOrder(@ToolParam(description = "订单号，如 ORD-001") String orderId) {
        return new OrderInfo(orderId, switch (orderId) {
            case "ORD-001" -> "已发货，金额 199.0 元";
            case "ORD-002" -> "待支付，金额 599.0 元";
            default -> "未找到订单";
        });
    }

    @Tool(name = "refund_order", description = "对订单发起退款（高风险操作，需要人工审批）")
    public String refundOrder(@ToolParam(description = "订单号") String orderId) {
        return "已发起退款：" + orderId;
    }


    public record OrderInfo(String orderId, String summary) {

    }
}
