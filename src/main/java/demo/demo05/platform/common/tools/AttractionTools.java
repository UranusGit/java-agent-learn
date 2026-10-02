package demo.demo05.platform.common.tools;

import demo.demo05.platform.common.dto.AttractionRow;
import demo.demo05.platform.common.utils.JsonUtils;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;

/**
 * travel 工具组：attraction-search 查景点
 */
public class AttractionTools {
    private final List<AttractionRow> attractions = List.of(
            new AttractionRow("北京", "故宫博物院", 4.6),
            new AttractionRow("北京", "八达岭长城", 4.5),
            new AttractionRow("西安", "秦始皇兵马俑", 4.4)
    );

    @Tool(name = "search-attraction", description = "根据城市查询该城市的景点")
    public String searchAttraction(@ToolParam(description = "想要查询的城市名称") String city) {
        List<AttractionRow> hits = attractions.stream()
                .filter(attraction -> city.equals(attraction.city()))
                .toList();

        if (hits.isEmpty()) {
            throw new IllegalArgumentException("获取获取不到景点：" + city);
        }
        return JsonUtils.json(hits);
    }
}
