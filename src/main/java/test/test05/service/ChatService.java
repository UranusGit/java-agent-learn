package test.test05.service;

import jakarta.annotation.PostConstruct;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import test.test05.utils.SplitterUtils;

import java.util.List;

@Service
public class ChatService {
    private final ChatClient client;
    private final VectorStore vectorStore;


    public ChatService(ChatClient client, VectorStore vectorStore) {
        this.client = client;
        this.vectorStore = vectorStore;
    }

    @PostConstruct
    public void addDocument() {
        List<Document> documents = SplitterUtils.getDocuments();
        vectorStore.add(documents);
    }

    public Flux<String> chat(String message) {
        return client.prompt()
                .user(message)
                .stream()
                .content();
    }

    public void embeddingDocument() {

    }
}
