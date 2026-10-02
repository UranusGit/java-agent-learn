package demo.demo05.platform.common.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class BookSearchTools {
    public Map<String, Book> map = new HashMap<>();

    @Tool(name = "get-book", description = "通过图书名称，获取图书详情")
    public Book getBook(@ToolParam(description = "图书名称") String name) {
        Book book = map.get(name);
        if (book == null) {
            return null;
        }
        return book;
    }

    @Tool(name = "add-book", description = "添加图书进入图书系统")
    public String addBook(@ToolParam(description = "图书名称") String name,
                          @ToolParam(description = "图书描述") String description,
                          @ToolParam(description = "图书作者") String author) {
        Book book = new Book(name, description, author);
        map.put(name, book);

        return name;
    }

    @Tool(name = "get-books", description = "获取图书列表")
    public List<Book> getBooks() {
        return map.values().stream().toList();
    }


    public record Book(String name, String description, String author) {

    }
}
