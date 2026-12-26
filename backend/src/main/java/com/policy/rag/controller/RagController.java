package com.policy.rag.controller;

import com.policy.rag.common.Result;
import com.policy.rag.dto.AskResult;
import com.policy.rag.service.CacheService;
import com.policy.rag.service.RagService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 清单指定的 RAG 接口路径：/rag/loadDoc（入库）+ /rag/ask（问答）
 * 底层复用 RagService，与 /api/document、/api/chat 是同一套实现
 */
@RestController
@RequestMapping("/rag")
public class RagController {

    private final RagService ragService;
    private final CacheService cacheService;

    public RagController(RagService ragService, CacheService cacheService) {
        this.ragService = ragService;
        this.cacheService = cacheService;
    }

    /**
     * 上传纯文本：切片 → 向量化 → 存入向量库
     * 请求体：{"content": "政策正文..."}
     */
    @PostMapping("/loadDoc")
    public Result<String> loadDoc(@RequestBody Map<String, String> body) {
        try {
            String content = body.get("content");
            int chunks = ragService.loadText(content, 300);
            return Result.success("文档入库完成，共 " + chunks + " 个切片");
        } catch (Exception e) {
            return Result.fail(e.getMessage());
        }
    }

    /**
     * 问答：先查 Redis 缓存，未命中再 检索向量库 → 大模型生成
     * 请求体：{"question": "..."}
     * 返回：{"answer": "...", "cacheHit": true/false, "costMs": 12}
     */
    @PostMapping("/ask")
    public Result<Map<String, Object>> ask(@RequestAttribute("userId") Long userId,
                                           @RequestBody Map<String, String> body) {
        try {
            AskResult r = ragService.ask(body.get("question"), null, userId);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("answer", r.getAnswer());
            data.put("cacheHit", r.isCacheHit());
            data.put("costMs", r.getCostMs());
            return Result.success(data);
        } catch (Exception e) {
            return Result.fail(e.getMessage());
        }
    }

    /** 缓存统计：Redis 是否可用、当前缓存条数、本次启动命中/未命中次数 */
    @GetMapping("/cache/stats")
    public Result<Map<String, Object>> cacheStats() {
        return Result.success(cacheService.stats());
    }

    /** 清空全部问答缓存（演示“清缓存后再问一次又变慢”） */
    @DeleteMapping("/cache")
    public Result<Map<String, Object>> clearCache() {
        long n = cacheService.clear();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cleared", n);
        return Result.success(data);
    }
}
