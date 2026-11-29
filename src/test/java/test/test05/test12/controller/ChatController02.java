package test.test05.test12.controller;

import org.springframework.ai.document.Document;
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.core.io.FileSystemResource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.util.List;

@RestController
@RequestMapping("/test02")
public class ChatController02 {
    private final SimpleVectorStore store;
    private final TokenTextSplitter splitter = TokenTextSplitter.builder()
            .withChunkSize(400) // 每块的上限 400 token
            .withMinChunkSizeChars(150) // 标点阶段点必须超过 150 字符才生效 -- 防止切出太碎的块
            .withMinChunkLengthToEmbed(5) // 不足 5 字符的碎块直接丢弃，不嵌入不入库
            .withMaxNumChunks(10000) // 单文档最多切 10000 块，到上限后剩余文本整体作最后一块
            .withKeepSeparator(true) // true 标点/换行保留在块内；false 会把换行替换成空格，中文必须 true
            .withPunctuationMarks(List.of('。', '！', '？', '；', '\n')) // 句子边界标点集：默认只有应为，中文必须显示配置
            .build();


    public ChatController02(SimpleVectorStore store) {
        this.store = store;
    }

    @GetMapping("/ingest")
    public Flux<String> ingest(String name, String tenantId) {
        return Flux.defer(() -> {
            importOne(Path.of("学习文档", name + ".md"), tenantId);
            return Flux.just(String.format("%s 完成", name));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public void importOne(Path path, String tenantId) {
        TextReader reader = new TextReader(new FileSystemResource(path.toFile()));
        List<Document> documents = reader.get();
        List<Document> chunks = splitter.apply(documents);
        for (Document chunk : chunks) {
            chunk.getMetadata().put("tenant", tenantId);
            chunk.getMetadata().put("source", path);
        }
        store.add(chunks);
    }
}
