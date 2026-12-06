package test.test15.chat.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import test.test15.chat.common.dto.TicketClassification;
import test.test15.chat.service.TicketClassifierService;

/**
 * 分类端点：演示结构化输出的对外形态
 */
@RestController
@RequestMapping("/test15/ticket")
public class TickerController {
    private final TicketClassifierService classify;

    public TickerController(TicketClassifierService classify) {
        this.classify = classify;
    }

    @GetMapping("/classify")
    public Mono<TicketClassification> classify(String message) {
        return classify.classify(message);
    }
}
