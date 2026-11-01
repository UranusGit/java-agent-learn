package demo.demo06.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Slf4j
@Configuration
public class ObservationConfig {
    @Bean
    public ObservationHandler<ChatModelObservationContext> chatModelObservationContextObservationHandler() {
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ChatModelObservationContext;
            }

            @Override
            public void onStart(ChatModelObservationContext context) {
                String message = context.getRequest().getUserMessage().getText();
                log.info("[REQ]: {}", message);
            }

            @Override
            public void onStop(ChatModelObservationContext context) {
                String resp = context.getResponse().getResult().getOutput().getText();
                log.info("[RESP]: {}", resp);
            }
        };
    }
}
