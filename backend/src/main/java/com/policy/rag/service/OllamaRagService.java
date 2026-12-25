package com.policy.rag.service;

import com.policy.rag.dto.AskResult;
import com.policy.rag.util.OllamaClient;
import com.policy.rag.util.QdrantBClient;
import com.policy.rag.util.TextSplitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 线路 B RAG 核心业务：本地向量化入库 + 本地大模型问答。
 * 流程与 A 线完全对齐，方便论文做对比实验。
 */
@Service
public class OllamaRagService {

    private static final Logger log = LoggerFactory.getLogger(OllamaRagService.class);

    private final OllamaClient ollamaClient;
    private final QdrantBClient qdrantBClient;
    private final TextSplitter textSplitter;
    private final CacheService cacheService;

    /** B 线全局向量点 ID 起点，避免分块 ID 冲突 */
    private long vectorIdSeed = System.currentTimeMillis();

    public OllamaRagService(OllamaClient ollamaClient, QdrantBClient qdrantBClient,
                            TextSplitter textSplitter, CacheService cacheService) {
        this.ollamaClient = ollamaClient;
        this.qdrantBClient = qdrantBClient;
        this.textSplitter = textSplitter;
        this.cacheService = cacheService;
    }

    /**
     * 文档入库：切片 → 本地 nomic-embed-text 向量化 → 存入 Qdrant B 线集合
     *
     * @param text      政策文档纯文本
     * @param chunkSize 切片字数（<=0 时用默认 300）
     * @return 切片数量
     */
    public int ingest(String text, int chunkSize) {
        if (text == null || text.isBlank()) {
            throw new RuntimeException("文档内容不能为空");
        }
        qdrantBClient.ensureCollection();
        int size = chunkSize > 0 ? chunkSize : 300;
        List<String> chunks = textSplitter.splitBySize(text, size);
        if (chunks.isEmpty()) {
            throw new RuntimeException("文档切片为空");
        }
        log.info("[B线] 文档切出 {} 个切片，开始本地向量化", chunks.size());

        List<List<Float>> vectors = ollamaClient.embedBatch(chunks);
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("text", chunks.get(i));
            payload.put("content", chunks.get(i));
            qdrantBClient.upsertPoint(++vectorIdSeed, vectors.get(i), payload);
        }
        log.info("[B线] 文档入库完成，共 {} 块", chunks.size());
        cacheService.clear(); // 知识变了，旧缓存作废
        return chunks.size();
    }

    /**
     * RAG 问答：问题本地向量化 → Qdrant B 线召回 top3 → 拼接上下文 → 本地 qwen 生成答案
     */
    public String chat(String question) {
        return chatWithCache(question).getAnswer();
    }

    /**
     * 问答（带 Redis 缓存，线路 B）：命中缓存直接返回，不调本地模型
     */
    public AskResult chatWithCache(String question) {
        if (question == null || question.isBlank()) {
            throw new RuntimeException("问题不能为空");
        }
        long start = System.currentTimeMillis();

        String cached = cacheService.get("B", question);
        if (cached != null) {
            long cost = System.currentTimeMillis() - start;
            log.info("[B线] 问题[{}] 命中 Redis 缓存，耗时 {}ms", question, cost);
            return AskResult.of(cached, true, cost);
        }

        qdrantBClient.ensureCollection();

        List<Float> qVector = ollamaClient.embed(question);
        List<String> contexts = qdrantBClient.search(qVector, 3);
        String context = String.join("\n\n", contexts);
        log.info("[B线] 问题[{}]检索到 {} 个相关片段", question, contexts.size());

        String answer = ollamaClient.chat(question, context);
        cacheService.put("B", question, answer);

        long cost = System.currentTimeMillis() - start;
        log.info("[B线] 问题[{}] 未命中缓存，完整链路耗时 {}ms，答案已写入缓存", question, cost);
        return AskResult.of(answer, false, cost);
    }

    /**
     * 探测 Ollama 本地服务是否可用
     */
    public boolean ollamaAvailable() {
        return ollamaClient.isAvailable();
    }
}
