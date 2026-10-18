package test.test04.utils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public class DotEnvUtils {
    public static Map<String, String> load() throws IOException {
        Map<String, String> map = new HashMap<>();
        for (String line : Files.readAllLines(Path.of(".env"))) {
            line = line.contains("#") ? line.substring(0, line.indexOf("#")) : line;
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String key = line.substring(0, line.indexOf("="));
            String value = line.substring(line.indexOf("=") + 1);
            map.put(key, value);
        }
        return map;
    }
}
