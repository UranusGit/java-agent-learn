package demo.demo05.platform.service;

import demo.demo05.platform.callback.RemoteToolCallback;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 工具注册表：业务线 → 工具描述；按线 + 名字解析出可调用的 ToolCallback
 */
@Service
@Slf4j
public class ToolRegistryService {
    private final List<Registration> registrations = new CopyOnWriteArrayList<>();

    /**
     * 注册：业务线启动时调用
     *
     * @param businessLine
     * @param specs
     */
    public void register(String businessLine, List<ToolSpec> specs) {
        specs.forEach(spec -> registrations.add(new Registration(businessLine, spec)));
    }

    /**
     * 按业务线 + 声明的工具过滤，产出真正可执行的远程回调
     */
    public List<ToolCallback> resolve(String businessLine, List<String> requestTools) {

        return registrations.stream()
                .filter(r -> r.businessLine().equals(businessLine))
                .filter(r -> requestTools.contains(r.spec().name()))
                .map(r -> (ToolCallback) new RemoteToolCallback(businessLine, r.spec()))
                .toList();
    }

    /**
     * 查询某线已经注册的全部工具名（管理端点，验证注册是否成功）
     *
     * @return
     */
    public Map<String, List<String>> registeredToolName() {
        return Map.of("lines", registrations.stream()
                .map(r -> r.businessLine() + ":" + r.spec().name())
                .distinct()
                .toList());
    }

    public record ToolSpec(String name, String description, String inputSchema) {

    }

    public record Registration(String businessLine, ToolSpec spec) {

    }
}
