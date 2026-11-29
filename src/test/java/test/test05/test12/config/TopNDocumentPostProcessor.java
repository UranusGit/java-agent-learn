package test.test05.test12.config;

import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;

import java.util.Comparator;
import java.util.List;

public class TopNDocumentPostProcessor implements DocumentPostProcessor {
    private final int maxDocuments;

    public TopNDocumentPostProcessor(int maxDocuments) {
        this.maxDocuments = maxDocuments;
    }

    @Override
    public List<Document> process(Query query, List<Document> documents) {
        return documents.stream()
                .sorted(Comparator.comparingDouble(
                                (Document doc) -> doc.getScore() != null ? doc.getScore() : 0.0
                        ).reversed()
                )
                .limit(maxDocuments)
                .toList();
    }
}
