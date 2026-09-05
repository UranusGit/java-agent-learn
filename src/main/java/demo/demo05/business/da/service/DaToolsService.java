package demo.demo05.business.da.service;

import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

@Service
public class DaToolsService {
    private final ObjectMapper objectMapper;

    public static final JsonSchema SQL_QUERY_SCHEMA = new JsonSchema(
            "object", Map.of("sql", new PropertySpec("string")), List.of("sql")
    );

    public DaToolsService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 按照名称自行工具，arguments 是 JSON 字符串
     *
     * @param name
     * @param arguments
     * @return
     */
    public String execute(String name, String arguments) {
        return switch (name) {
            case "sql.query" -> sqlQuery(arguments);
            default -> write(new ToolError("未知工具: " + name, "查看 GET /tools 的工具清单"));
        };
    }

    /**
     * sql查询方法
     *
     * @param arguments
     * @return
     */
    private String sqlQuery(String arguments) {
        try {
            SqlQueryArgs args = objectMapper.readValue(arguments, SqlQueryArgs.class);
            // 真实实现接查询引擎（SQL 网关）；此处返回示意数据
            List<SalesRow> rows = List.of(new SalesRow("2026-07", 123456.0));
            return write(new SqlQueryResult(args.sql(), rows));
        } catch (Exception e) {
            // 可行动错误信息：error 说错哪里了，fix 告诉则呢么改正
            return write(new ToolError("arguments 反序列化失败", "传 JSON 对象，含一个字符串字段 sql，取值为要执行的 SQL 语句；形态参数 GET /tools 返回的 inputSchema"));

        }
    }

    private String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("工具结果序列化失败", e);
        }
    }

    public record SqlQueryArgs(String sql) {

    }

    public record SalesRow(String month, double amount) {

    }

    public record SqlQueryResult(String sql, List<SalesRow> rows) {

    }

    public record ToolError(String error, String fix) {

    }

    public record PropertySpec(String type) {

    }

    public record JsonSchema(String type, Map<String, PropertySpec> properties, List<String> required) {

    }
}
