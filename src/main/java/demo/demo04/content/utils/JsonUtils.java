package demo.demo04.content.utils;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

public class JsonUtils<T> {
    private static final ObjectMapper mapper = new ObjectMapper();

    public static String json(Object obs) {
        return mapper.writeValueAsString(obs);
    }

    public static <T> T getObj(String json, Class<T> clazz) {
        return mapper.readValue(json, clazz);
    }

    public static <T> T getObj(String json, TypeReference<T> reference) {
        return mapper.readValue(json, reference);
    }
}
