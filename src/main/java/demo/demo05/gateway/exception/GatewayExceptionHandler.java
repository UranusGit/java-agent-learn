package demo.demo05.gateway.exception;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;

@Configuration
public class GatewayExceptionHandler {
    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<GatewayError> SecurityExceptionHandler(SecurityException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(new GatewayError(e.getMessage()));
    }
}
