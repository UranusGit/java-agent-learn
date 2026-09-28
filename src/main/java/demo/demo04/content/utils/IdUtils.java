package demo.demo04.content.utils;

import java.util.UUID;

public class IdUtils {
    public static String createId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
