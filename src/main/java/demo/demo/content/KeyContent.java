package demo.demo.content;

public class KeyContent {
    public static final String END_KEY = "##END##";
    private static final String CHUNK_KEY = "demo:chunk:%s:%s";

    public static String getChunkKey(String sessionId, String runId) {
        return String.format(CHUNK_KEY, sessionId, runId);
    }
}
