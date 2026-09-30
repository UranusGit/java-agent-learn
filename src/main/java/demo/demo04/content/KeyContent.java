package demo.demo04.content;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class KeyContent {
    private static final String CHUNK_KEY = "chunk:%s:%s";
    private static final String RUNNER_KEY = "runner:%s:%s";
    private static final String CHANNEL_KEY = "channel:%s:%s";
    private static final String QUOTA_KEY = "quota:%s:%s";
    private static final String STOP_SEMAPHORE = "semaphore:control:stop";
    private static final String END_KEY = "##END##";


    public static String getChunkKey(String sessionId, String runId) {
        return String.format(CHUNK_KEY, sessionId, runId);
    }

    public static String getRunnerKey(String sessionId, String runId) {
        return String.format(RUNNER_KEY, sessionId, runId);
    }

    public static String getChannelKey(String sessionId, String runId) {
        return String.format(CHANNEL_KEY, sessionId, runId);
    }

    public static String getQuotaKey(String sessionId) {
        return String.format(QUOTA_KEY, LocalDateTime.now().format(DateTimeFormatter.BASIC_ISO_DATE), sessionId);
    }

    public static String getStopSemaphore() {
        return STOP_SEMAPHORE;
    }

    public static String getEndKey() {
        return END_KEY;
    }
}
