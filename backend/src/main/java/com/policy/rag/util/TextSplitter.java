package com.policy.rag.util;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 文本分块工具：按固定字数切分，块之间保留重叠，避免语义被切断
 */
@Component
public class TextSplitter {

    /** 每块最大字数 */
    private static final int CHUNK_SIZE = 500;
    /** 相邻块重叠字数 */
    private static final int OVERLAP = 100;

    /**
     * 把长文本切成小块
     */
    public List<String> split(String text) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return chunks;
        }
        // 归一化换行与多余空白
        String normalized = text.replace("\r\n", "\n")
                .replace("\r", "\n")
                .replaceAll("[ \t]+", " ")
                .strip();
        int len = normalized.length();
        int start = 0;
        while (start < len) {
            int end = Math.min(start + CHUNK_SIZE, len);
            String chunk = normalized.substring(start, end).strip();
            if (!chunk.isBlank()) {
                chunks.add(chunk);
            }
            if (end >= len) {
                break;
            }
            start = end - OVERLAP;
        }
        return chunks;
    }

    /**
     * 按指定字数简单切块（无重叠），对应清单里的 DocSplitUtil.split(text, chunkSize)
     */
    public java.util.List<String> splitBySize(String text, int chunkSize) {
        java.util.List<String> chunks = new java.util.ArrayList<>();
        if (text == null || text.isBlank() || chunkSize <= 0) {
            return chunks;
        }
        int idx = 0;
        while (idx < text.length()) {
            int end = Math.min(idx + chunkSize, text.length());
            chunks.add(text.substring(idx, end));
            idx = end;
        }
        return chunks;
    }
}
