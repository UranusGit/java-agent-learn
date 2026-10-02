package demo.demo05.platform.common.tools;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.HashMap;
import java.util.Map;

@Slf4j
public class TodoTools {
    private final Map<String, String> map = new HashMap<>();

    @Tool(name = "create-todo", description = "创建一个待办事项，返回待办事项ID")
    public String createTodo(@ToolParam(description = "待办事项描述") String description) {
        String id = "todo-" + Integer.toHexString(description.hashCode());
        map.put(id, description);
        log.info(map.toString());
        return id;
    }

    @Tool(name = "all-todos", description = "获取所有的待办事项列表")
    public Map<String, String> getAllTodos() {
        log.info(map.toString());
        return map;
    }


    @Tool(name = "delete-todo", description = "通过待办事项ID，删除待办事项")
    public String deleteTodo(@ToolParam(description = "待办事项ID") String id) {
        map.remove(id);
        log.info(map.toString());
        return id;
    }
}
