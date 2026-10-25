package test.test05.utils;

import org.springframework.ai.document.Document;
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;

import java.util.List;

public class SplitterUtils {
    public static List<Document> getDocuments() {
        TokenTextSplitter splitter = TokenTextSplitter.builder()
                .withChunkSize(800) // 每个 chunk 的size数
                .withMinChunkSizeChars(4096) // chunk内最小段落字符
                .withMinChunkLengthToEmbed(5) // 短于这个数字就不存入数据库
                .withMaxNumChunks(10000) // 单文档最大chunk数
                .withKeepSeparator(true) // 切分时保留分割符
                .build();
        List<Document> documents = new TextReader("classpath:文档/RAG材料/中文公版/西游记.txt").get();
        return splitter.apply(documents);
    }
}
