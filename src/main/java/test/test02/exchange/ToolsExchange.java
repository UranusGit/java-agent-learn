package test.test02.exchange;


import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;
import reactor.core.publisher.Mono;
import test.test02.content.ToolHubDefinition;

import java.util.List;

@HttpExchange(url = "/test02/tools")
public interface ToolsExchange {
    @GetExchange
    Mono<ResponseEntity<List<ToolHubDefinition>>> tools();

    @PostExchange("/execute")
    ResponseEntity<String> execute(@RequestBody ToolExecuteRequest request);
}
