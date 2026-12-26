package com.policy.rag.util;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TextSplitter 单元测试：空文本、短文本、长文本重叠切分与按固定长度切分。
 */
class TextSplitterTest {

    private final TextSplitter splitter = new TextSplitter();

    @Test
    void nullOrBlankTextReturnsEmptyList() {
        assertTrue(splitter.split(null).isEmpty());
        assertTrue(splitter.split("   \n\t ").isEmpty());
    }

    @Test
    void shortTextStaysInOneChunk() {
        List<String> chunks = splitter.split("  你好，政策问答系统。  ");
        assertEquals(1, chunks.size());
        assertEquals("你好，政策问答系统。", chunks.get(0));
    }

    @Test
    void longTextIsSplitWithOverlap() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 1200; i++) {
            sb.append((char) ('a' + (i % 26)));
        }
        String text = sb.toString();

        List<String> chunks = splitter.split(text);
        assertEquals(3, chunks.size(), "1200 字按 500/100 重叠应切成 3 块");
        assertEquals(500, chunks.get(0).length());
        assertEquals(500, chunks.get(1).length());
        assertEquals(400, chunks.get(2).length());
        // 第二块开头 100 字 = 第一块结尾 100 字（重叠 100）
        assertEquals(chunks.get(0).substring(400), chunks.get(1).substring(0, 100));
        // 第三块开头 100 字 = 第二块结尾 100 字
        assertEquals(chunks.get(1).substring(400), chunks.get(2).substring(0, 100));
    }

    @Test
    void splitBySizeAndInvalidArguments() {
        assertEquals(List.of("abc", "def", "gh"), splitter.splitBySize("abcdefgh", 3));
        assertTrue(splitter.splitBySize("abcdef", 0).isEmpty());
        assertTrue(splitter.splitBySize(null, 10).isEmpty());
        assertTrue(splitter.splitBySize("   ", 10).isEmpty());
    }
}
