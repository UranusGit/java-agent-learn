package demo.demo04.config.exceptions;

public class QuotaException extends Exception {
    public QuotaException(String sessionId) {
        super("quota exceeded: " + sessionId);
    }
}
