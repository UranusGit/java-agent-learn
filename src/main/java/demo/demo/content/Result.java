package demo.demo.content;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Result<T> {
    private String id;
    private String type;
    private T data;
    private int code;
    private String message;

    public static <T> Result<T> success(T data) {
        Result<T> result = new Result<>();
        result.setCode(200);
        result.setData(data);
        return result;
    }

    public static <T> Result<T> success(String id, T data, String type) {
        Result<T> result = new Result<>();
        result.setId(id);
        result.setCode(200);
        result.setData(data);
        result.setType(type);
        return result;
    }


    public static <T> Result<T> of(String id, T data, String type, int code) {
        Result<T> result = new Result<>();
        result.setId(id);
        result.setCode(code);
        result.setData(data);
        result.setType(type);
        return result;
    }

    public static <T> Result<T> error(String id, String message, int code) {
        Result<T> result = new Result<>();
        result.setId(id);
        result.setCode(code);
        result.setMessage(message);
        result.setType("error");
        return result;
    }
}
