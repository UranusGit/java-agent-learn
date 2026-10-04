package learn.learn05.handler;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@Slf4j
public class ObservationContextHandler {
    @Bean
    public ObservationHandler<ToolCallingObservationContext> toolCallingObservationContextObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ToolCallingObservationContext;
            }

            @Override
            public void onStop(ToolCallingObservationContext context) {
                String args = context.getToolCallArguments();
                String result = context.getToolCallResult();
                String name = context.getToolDefinition().name();
                log.info("调用方法，名称是：{}，参数是：{}，结果是：{}", name, args, result);
            }
        };
    }

    @Bean
    public ObservationHandler<ChatModelObservationContext> chatModelObservationContextObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ChatModelObservationContext;
            }

            @Override
            public void onStop(ChatModelObservationContext context) {
                String message = context.getRequest().getUserMessage().getText();
                String response = context.getResponse().getResult().getOutput().getText();
                log.info("请求为：{}，响应为：{}", message, response);
            }
        };
    }
}
