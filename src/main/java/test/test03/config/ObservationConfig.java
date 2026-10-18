package test.test03.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@Slf4j
public class ObservationConfig {
    @Bean
    public ObservationHandler<ChatClientObservationContext> chatClientObservationContextObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ChatClientObservationContext;
            }

            @Override
            public void onStart(ChatClientObservationContext context) {
                log.info("ChatClientObservationContext onStart {}", context.getRequest().prompt().getUserMessage().getText());
            }

            @Override
            public void onStop(ChatClientObservationContext context) {
                log.info("ChatClientObservationContext onStop {}", context.getResponse().chatResponse().getResult().getOutput().getText());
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
            public void onStart(ChatModelObservationContext context) {
                log.info("ChatModelObservationContext onStart {}", context.getRequest().getUserMessage().getText());
            }

            @Override
            public void onStop(ChatModelObservationContext context) {
                log.info("ChatModelObservationContext onStop {}", context.getResponse().getResult().getOutput().getText());
            }
        };
    }

    @Bean
    public ObservationHandler<ToolCallingObservationContext> toolCallingObservationContextObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ToolCallingObservationContext;
            }

            @Override
            public void onStart(ToolCallingObservationContext context) {
                log.info("ToolCallingObservationContext onStart {}", context.getToolDefinition());
            }

            @Override
            public void onStop(ToolCallingObservationContext context) {
                log.info("ToolCallingObservationContext onStop {}", context.getToolCallResult());
            }
        };
    }
}
