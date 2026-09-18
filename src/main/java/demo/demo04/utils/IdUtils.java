package demo.demo04.utils;

import java.util.UUID;

public class IdUtils {
    public static String createId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
