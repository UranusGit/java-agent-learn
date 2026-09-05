package demo.demo05.platform.chat;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo05/chat")
public class ChatController {
    @GetMapping
    public String chat(String prompt) {
        return prompt;
    }
}
