package com.policy.rag.controller;

import com.policy.rag.common.Result;
import com.policy.rag.dto.AskResult;
import com.policy.rag.dto.ChatRequest;
import com.policy.rag.dto.IngestRequest;
import com.policy.rag.service.OllamaRagService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 线路 B（Ollama 本地全链路）接口，和 A 线 /rag 对齐，方便对比实验。
 */
@RestController
@RequestMapping("/rag/b")
public class RagBController {

    private static final Logger log = LoggerFactory.getLogger(RagBController.class);

    private final OllamaRagService ragService;

    public RagBController(OllamaRagService ragService) {
        this.ragService = ragService;
    }

    /**
     * POST /rag/b/ingest  上传政策文档（纯文本），本地向量化入库
     */
    @PostMapping("/ingest")
    public Result<Map<String, Object>> ingest(@Valid @RequestBody IngestRequest req) {
        try {
            int chunks = ragService.ingest(req.getText(), req.getChunkSize());
            return Result.success(Map.of("chunks", chunks, "message", "文档入库完成"));
        } catch (Exception e) {
            log.error("[B线] 入库失败: {}", e.getMessage(), e);
            return Result.fail("入库失败：" + e.getMessage());
        }
    }

    /**
     * POST /rag/b/chat  问答，走 Ollama 本地大模型（带 Redis 缓存）
     */
    @PostMapping("/chat")
    public Result<Map<String, Object>> chat(@Valid @RequestBody ChatRequest req) {
        try {
            AskResult r = ragService.chatWithCache(req.getQuestion());
            return Result.success(Map.of(
                    "answer", r.getAnswer(),
                    "cacheHit", r.isCacheHit(),
                    "costMs", r.getCostMs()));
        } catch (Exception e) {
            log.error("[B线] 问答失败: {}", e.getMessage(), e);
            return Result.fail("问答失败：" + e.getMessage());
        }
    }

    /**
     * GET /rag/b/health  探测本地 Ollama 服务是否可用
     */
    @GetMapping("/health")
    public Result<Map<String, Object>> health() {
        boolean ok = ragService.ollamaAvailable();
        return Result.success(Map.of("available", ok));
    }
}
