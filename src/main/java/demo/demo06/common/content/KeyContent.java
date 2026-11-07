package demo.demo06.common.content;

public class KeyContent {
    public final static String END = "##END##";
    private final static String SESSION_RUN_KEY = "demo06:run:%s:%s";

    public static String getSessionRun(String sessionId, String runId) {
        return String.format(SESSION_RUN_KEY, sessionId, runId);
    }
}
