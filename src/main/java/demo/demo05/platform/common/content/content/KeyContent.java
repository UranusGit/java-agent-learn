package demo.demo05.platform.common.content.content;

public class KeyContent {
    private static final String CHUNK_KEY = "demo05:%s:%s:%s";
    private static final String TOKEN_KEY = "demo05:%s:%s";
    private static final String END_KEY = "##END##";

    public static String getEnd() {
        return END_KEY;
    }

    public static String getChunkKey(String robotId, String sessionId, String runId) {
        return String.format(CHUNK_KEY, robotId, sessionId, runId);
    }

    public static String getTokenKey(String robotId, String sessionId) {
        return String.format(TOKEN_KEY, robotId, sessionId);
    }
}
