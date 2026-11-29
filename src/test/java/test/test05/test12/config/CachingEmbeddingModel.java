package test.test05.test12.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
public class CachingEmbeddingModel implements EmbeddingModel {
    private final EmbeddingModel delegate;
    private final Map<String, float[]> cache = new ConcurrentHashMap<>();

    public CachingEmbeddingModel(EmbeddingModel delegate) {
        this.delegate = delegate;
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        return delegate.call(request);
    }

    @Override
    public float[] embed(String text) {
        log.info("===========");
        return cache.computeIfAbsent(text, s -> delegate.embed(text));
    }

    @Override
    public float[] embed(Document document) {
        return delegate.embed(document);
    }
}
