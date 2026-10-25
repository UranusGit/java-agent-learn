package test.test05.test;

import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;

import java.util.List;

public class Test02 {
    public static void main(String[] args) {
        TokenTextSplitter splitter = TokenTextSplitter.builder()
                .withChunkSize(800) // 每个 chunk 的size数
                .withMinChunkSizeChars(100) // chunk内最小段落字符
                .withMinChunkLengthToEmbed(5) // 短于这个数字就不存入数据库
                .withMaxNumChunks(10000) // 单文档最大chunk数
                .withKeepSeparator(true) // 切分时保留分割符
                .build();
        List<Document> pdfDocs = new PagePdfDocumentReader("classpath:文档/RAG材料/论文PDF/2005.11401-RAG原始论文.pdf").get();
        for (Document document : splitter.apply(pdfDocs)) {
            System.out.println(document.toString().length());
        }
    }
}
