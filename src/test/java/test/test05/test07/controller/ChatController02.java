package test.test05.test07.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import test.test05.test07.config.ApprovalGateToolCallingManager;
import test.test05.test07.tools.TenantOrderTool;

import java.util.Map;

/**
 * 金融/支付的审批门禁——高危工具「待审批」不是异常，是一句回填
 */
@RestController
@RequestMapping("/test02")
public class ChatController02 {
    private final ChatClient chat;

    public ChatController02(ChatClient.Builder builder, ChatMemory memory) {
        this.chat = builder
                .defaultAdvisors(
                        MessageChatMemoryAdvisor
                                .builder(memory)
                                .build(),
                        ToolCallingAdvisor.builder()
                                .toolCallingManager(
                                        new ApprovalGateToolCallingManager(
                                                ToolCallingManager.builder().build()
                                        )
                                )
                                .build()
                )
                .build();
    }

    @GetMapping("/chat")
    public String chat(String message, String tenantId, String session) {
        return chat.prompt()
                .user(message)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, session))
                .tools(new TenantOrderTool())
                .toolContext(Map.of("tenantId", tenantId))
                .call()
                .content();
    }

    @GetMapping("/approval")
    public String approval(String tool, String tenantId, String session) {
        ApprovalGateToolCallingManager.approval(tool);
        /*
         * 真实的企业级方案：
         * 构造 approval 实体，把方法名、args 快照、会话ID、发起人等记录到数据库，并返回工单号给前端
         * 前端审批通过后，系统按工单里的参数快照执行方法，获取结果
         * 将方法名+结果作为系统通知注入会话记忆，起恢复轮让模型继续执行后续任务
         */
        return chat.prompt()
                .user("已经批准，继续执行")
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, session))
                .tools(new TenantOrderTool())
                .toolContext(Map.of("tenantId", tenantId))
                .call()
                .content();
    }
}
