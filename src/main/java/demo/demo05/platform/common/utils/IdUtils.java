package demo.demo05.platform.common.utils;

import java.util.UUID;

public class IdUtils {
    public static String createId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
