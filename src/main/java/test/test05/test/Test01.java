package test.test05.test;

import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;

import java.util.List;

/**
 * 基础使用
 */
public class Test01 {
    public static void main(String[] args) {
        // PDF 按页拆分：一页一个 Document，并自动写入起止页码与文件名元数据
        List<Document> pdfDocs = new PagePdfDocumentReader("classpath:文档/RAG材料/论文PDF/2005.11401-RAG原始论文.pdf").get();
        System.out.println("pdfDocs = " + pdfDocs);
    }
}
