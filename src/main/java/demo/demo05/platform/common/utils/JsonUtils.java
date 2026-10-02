package demo.demo05.platform.common.utils;

import tools.jackson.databind.ObjectMapper;

public class JsonUtils<T> {
    private static final ObjectMapper mapper = new ObjectMapper();

    public static String json(Object data) {
        return mapper.writeValueAsString(data);
    }

    public static <T> T obj(String json, Class<T> clazz) {
        return mapper.readValue(json, clazz);
    }
}
