package demo.demo05.business.da.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/demo05/bussiness/da")
public class DataAnalyticsController {
    @GetMapping("/tools")
    public List<String> enabledTools() {
        return List.of("sql.query", "schema.schema.describe");
    }
}
