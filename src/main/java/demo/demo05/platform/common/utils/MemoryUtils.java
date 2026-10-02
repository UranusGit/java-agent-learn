package demo.demo05.platform.common.utils;

public class MemoryUtils {
    private static final String SESSION_KEY = "%s:%s";

    public static String getSessionKey(String assistantLine, String sessionId) {
        return String.format(SESSION_KEY, assistantLine, sessionId);
    }
}
