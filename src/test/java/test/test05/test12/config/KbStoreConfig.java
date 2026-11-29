package test.test05.test12.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

@Configuration
@Slf4j
public class KbStoreConfig {
    private final File snapshot = new File("学习文档/rag-test-12/snapshot-test-12.json");

    @Bean
    public SimpleVectorStore vectorStore(EmbeddingModel embeddingModel) throws IOException {
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel)
                .build();

        if (snapshot.exists()) {
            store.load(snapshot);
            System.out.println("已经有了，取消初始化！");
            return store;
        }

        TokenTextSplitter splitter = splitter();
        List<Document> all = new ArrayList<>();

        try (Stream<Path> files = Files.list(Path.of("学习文档", "rag-test-12"))) {
            for (Path path : files.filter(p -> p.getFileName().toString().endsWith(".txt"))
                    .sorted()
                    .toList()) {
                all.addAll(chunkFile(splitter, path));
            }
        }
        // add 的契约：内部完成批量嵌入 + 存储：不要自己先 embed 再 add，否则双重嵌入成本翻倍
        store.add(all);
        store.save(snapshot); // 首次导入之后保存固化快照
        log.info("【KbStore】启动导入 {} 个语料文件", all.size());
        return store;
    }

    public List<Document> chunkFile(TokenTextSplitter splitter, Path path) {
        String text = null;
        try {
            text = Files.readString(path);
        } catch (IOException e) {
            throw new IllegalStateException("语料获取失败：" + path, e);
        }

        // 文件名主干
        String base = path.getFileName().toString().replace(".txt", "");
        Document document = new Document(text,
                Map.of("tenant", tenantOf(base),
                        "source", path) // 来源标记

        );
        List<Document> chunks = splitter.apply(List.of(document));
        for (Document chunk : chunks) {
            chunk.getMetadata().put("tenant", tenantOf(base));
            chunk.getMetadata().put("source", path);
        }
        return chunks;
    }

    private String tenantOf(String base) {
        return base.startsWith("acme-") ? "acme" : "global";
    }

    public TokenTextSplitter splitter() {
        return TokenTextSplitter.builder()
                .withChunkSize(400) // 每块的上限 400 token
                .withMinChunkSizeChars(150) // 标点阶段点必须超过 150 字符才生效 -- 防止切出太碎的块
                .withMinChunkLengthToEmbed(5) // 不足 5 字符的碎块直接丢弃，不嵌入不入库
                .withMaxNumChunks(10000) // 单文档最多切 10000 块，到上限后剩余文本整体作最后一块
                .withKeepSeparator(true) // true 标点/换行保留在块内；false 会把换行替换成空格，中文必须 true
                .withPunctuationMarks(List.of('。', '！', '？', '；', '\n')) // 句子边界标点集：默认只有应为，中文必须显示配置
                .build();
    }
}
