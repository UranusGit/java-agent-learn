package test.test02.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import test.test02.content.RemoteToolCallback;
import test.test02.content.ToolHubDefinition;
import test.test02.exchange.ToolsExchange;

import java.util.List;

@Service
@Slf4j
public class ChatService {
    private final ChatClient client;
    private final ToolsExchange tools;

    public ChatService(ChatClient client, ToolsExchange tools) {
        this.client = client;
        this.tools = tools;
    }

    public Flux<String> chat(String message) {
        return tools.tools()
                .doOnSuccess(tools -> System.out.println("tools = " + tools.getBody()))
                .flatMapMany(tool -> {
                    List<ToolHubDefinition> definitions = tool.getBody();
                    List<RemoteToolCallback> remoteToolCallbackList = definitions.stream()
                            .map(definition -> new RemoteToolCallback(definition, tools))
                            .toList();
                    log.info("{}", remoteToolCallbackList);
                    return client.prompt()
                            .tools(remoteToolCallbackList)
                            .user(message)
                            .stream()
                            .content()
                            .subscribeOn(Schedulers.boundedElastic());
                }).subscribeOn(Schedulers.boundedElastic());

    }
}
