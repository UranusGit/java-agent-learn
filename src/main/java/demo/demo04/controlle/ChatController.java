package demo.demo04.controlle;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo04/chat")
public class ChatController {
    @PostMapping("/chat")
    public String chat(String message) {
        return message;
    }
}
