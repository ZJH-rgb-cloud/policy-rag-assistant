package com.policy.rag.service;

import com.policy.rag.dto.AskResult;
import com.policy.rag.entity.ChatRecord;
import com.policy.rag.entity.DocInfo;
import com.policy.rag.mapper.ChatRecordMapper;
import com.policy.rag.mapper.DocInfoMapper;
import com.policy.rag.util.PdfTextExtractor;
import com.policy.rag.util.QdrantClient;
import com.policy.rag.util.SiliconFlowClient;
import com.policy.rag.util.TextSplitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 核心业务：文档入库 + 问答
 */
@Service
public class RagService {

    private static final Logger log = LoggerFactory.getLogger(RagService.class);

    private final PdfTextExtractor pdfTextExtractor;
    private final TextSplitter textSplitter;
    private final SiliconFlowClient siliconFlowClient;
    private final QdrantClient qdrantClient;
    private final DocInfoMapper docInfoMapper;
    private final ChatRecordMapper chatRecordMapper;
    private final CacheService cacheService;

    /** 全局向量点 ID 起点（避免不同文档分块 ID 冲突） */
    private long vectorIdSeed = System.currentTimeMillis();

    public RagService(PdfTextExtractor pdfTextExtractor, TextSplitter textSplitter,
                      SiliconFlowClient siliconFlowClient, QdrantClient qdrantClient,
                      DocInfoMapper docInfoMapper, ChatRecordMapper chatRecordMapper,
                      CacheService cacheService) {
        this.pdfTextExtractor = pdfTextExtractor;
        this.textSplitter = textSplitter;
        this.siliconFlowClient = siliconFlowClient;
        this.qdrantClient = qdrantClient;
        this.docInfoMapper = docInfoMapper;
        this.chatRecordMapper = chatRecordMapper;
        this.cacheService = cacheService;
    }

    /**
     * 上传 PDF：解析 → 分块 → 向量化 → 存入 Qdrant → 记录到 MySQL
     */
    public DocInfo upload(MultipartFile file) {
        qdrantClient.ensureCollection();

        DocInfo docInfo = new DocInfo();
        docInfo.setDocName(file.getOriginalFilename());
        docInfo.setStatus(0);
        docInfoMapper.insert(docInfo);
        long docId = docInfo.getId();

        try {
            String text = pdfTextExtractor.extract(file);
            List<String> chunks = textSplitter.split(text);
            if (chunks.isEmpty()) {
                throw new RuntimeException("PDF 中没有可提取的文字（扫描件需 OCR，暂不支持）");
            }
            log.info("文档[{}]切出 {} 个文本块，开始向量化", docId, chunks.size());

            List<List<Float>> vectors = siliconFlowClient.embedBatch(chunks);
            for (int i = 0; i < chunks.size(); i++) {
                Map<String, Object> payload = new HashMap<>();
                payload.put("docId", docId);
                payload.put("docName", docInfo.getDocName());
                payload.put("content", chunks.get(i));
                qdrantClient.upsertPoint(++vectorIdSeed, vectors.get(i), payload);
            }

            docInfoMapper.updateStatus(docId, 1);
            docInfo.setStatus(1);
            cacheService.clear(); // 新文档入库后清空问答缓存，避免旧答案与新知识不一致
            log.info("文档[{}]向量化完成，共 {} 块", docId, chunks.size());
            return docInfo;
        } catch (Exception e) {
            // 失败时清理已写入的向量
            qdrantClient.deleteByDocId(docId);
            throw e;
        }
    }

    /**
     * 纯文本入库（对应清单的 /rag/loadDoc）：切片 → 向量化 → 存 Qdrant
     * 不写 MySQL 文档表，适合直接粘贴政策文本做快速测试
     *
     * @return 切片数量
     */
    public int loadText(String content, int chunkSize) {
        if (content == null || content.isBlank()) {
            throw new RuntimeException("文档内容不能为空");
        }
        qdrantClient.ensureCollection();
        List<String> chunks = textSplitter.splitBySize(content, chunkSize);
        log.info("纯文本切出 {} 个切片，开始向量化", chunks.size());
        List<List<Float>> vectors = siliconFlowClient.embedBatch(chunks);
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("text", chunks.get(i));
            payload.put("content", chunks.get(i));
            qdrantClient.upsertPoint(++vectorIdSeed, vectors.get(i), payload);
        }
        log.info("纯文本入库完成，共 {} 块", chunks.size());
        cacheService.clear(); // 知识变了，旧缓存作废
        return chunks.size();
    }

    /**
     * 问答（带 Redis 缓存）：先查缓存 → 命中直接返回；
     * 未命中才走 问题向量化 → Qdrant 检索 → 拼上下文 → 大模型生成 → 存 MySQL → 写缓存
     */
    public AskResult ask(String question) {
        return ask(question, null);
    }

    /**
     * 问答（可带会话 ID）：与 {@link #ask(String)} 完全同一套缓存与链路，
     * 只是把会话 ID 写进 chat_record，供智能助手“仅本地”模式归入多轮会话（2026-12-23 新增）。
     */
    public AskResult ask(String question, String sessionId) {
        if (question == null || question.isBlank()) {
            throw new RuntimeException("问题不能为空");
        }
        long start = System.currentTimeMillis();

        // ① 先查 Redis 缓存（命中则完全不调大模型）
        String cached = cacheService.get("A", question);
        if (cached != null) {
            long cost = System.currentTimeMillis() - start;
            log.info("[A线] 问题[{}] 命中 Redis 缓存，耗时 {}ms", question, cost);
            return AskResult.of(cached, true, cost);
        }

        // ② 未命中：走完整 RAG 链路
        qdrantClient.ensureCollection();

        List<Float> qVector = siliconFlowClient.embed(question);
        List<String> contexts = qdrantClient.search(qVector, 3);
        String context = String.join("\n\n", contexts);
        log.info("问题[{}]检索到 {} 个相关片段", question, contexts.size());

        String answer = siliconFlowClient.chat(question, context);

        ChatRecord record = new ChatRecord();
        record.setQuestion(question);
        record.setAnswer(answer);
        record.setSessionId(sessionId);
        chatRecordMapper.insert(record);

        // ③ 写入缓存，供下次同样的问题秒回
        cacheService.put("A", question, answer);

        long cost = System.currentTimeMillis() - start;
        log.info("[A线] 问题[{}] 未命中缓存，完整链路耗时 {}ms，答案已写入缓存", question, cost);
        return AskResult.of(answer, false, cost);
    }

    public List<DocInfo> listDocs() {
        return docInfoMapper.listAll();
    }

    public void deleteDoc(Long id) {
        qdrantClient.deleteByDocId(id);
        docInfoMapper.deleteById(id);
        cacheService.clear(); // 文档被删除，旧缓存作废
    }

    public List<ChatRecord> listChats() {
        return chatRecordMapper.listRecent();
    }
}
