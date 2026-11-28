package test.test05.test10.client.providers;

import io.modelcontextprotocol.client.McpSyncClient;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class ToolProvider implements ToolCallbackProvider {
    private final ToolCallbackProvider provider;
    private final AtomicReference<ToolCallback[]> snapshot = new AtomicReference<>(new ToolCallback[0]);
    private final List<McpSyncClient> clients;

    public ToolProvider(ToolCallbackProvider provider, List<McpSyncClient> clients) {
        this.provider = provider;
        this.clients = clients;
    }

    @Override
    public ToolCallback[] getToolCallbacks() {
        return snapshot.get();
    }

//    @Scheduled(fixedDelay = 1_000)
    public void refresh() {
        try {
            clients.forEach(McpSyncClient::ping);
            System.out.println("开始刷新！！！");
            snapshot.set(provider.getToolCallbacks());
            System.out.println("刷新完成！！！");
        } catch (Exception ignored) {
            System.out.println("同步失败！！！");
            snapshot.set(new ToolCallback[0]);
        }
    }
}
