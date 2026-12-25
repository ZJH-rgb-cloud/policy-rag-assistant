package com.policy.rag.util;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;

/**
 * PDF 文本提取工具（仅支持可选中文字的纯文本 PDF，扫描件需 OCR 不支持）
 */
@Component
public class PdfTextExtractor {

    private static final Logger log = LoggerFactory.getLogger(PdfTextExtractor.class);

    /**
     * 从上传的 PDF 中提取纯文本
     */
    public String extract(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new RuntimeException("上传文件为空");
        }
        String name = file.getOriginalFilename();
        if (name == null || !name.toLowerCase().endsWith(".pdf")) {
            throw new RuntimeException("只支持 PDF 文件");
        }
        try (InputStream in = file.getInputStream(); PDDocument doc = Loader.loadPDF(in.readAllBytes())) {
            PDFTextStripper stripper = new PDFTextStripper();
            String text = stripper.getText(doc);
            log.info("PDF {} 提取文本 {} 字符", name, text.length());
            return text;
        } catch (Exception e) {
            log.error("PDF 解析失败: {}", e.getMessage(), e);
            throw new RuntimeException("PDF 解析失败（请确认是可选中文字的 PDF）: " + e.getMessage(), e);
        }
    }
}
