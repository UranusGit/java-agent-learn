package demo.demo.utils;

import java.util.UUID;

public class IdUtils {
    public static String createId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
