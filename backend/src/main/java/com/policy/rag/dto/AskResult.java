package com.policy.rag.dto;

import lombok.Data;

/**
 * 问答结果（带缓存标记，2026-12-17 新增）
 * cacheHit=true 表示答案直接来自 Redis 缓存，没有调用大模型。
 */
@Data
public class AskResult {
    private String answer;
    private boolean cacheHit;
    private long costMs;

    public static AskResult of(String answer, boolean cacheHit, long costMs) {
        AskResult r = new AskResult();
        r.setAnswer(answer);
        r.setCacheHit(cacheHit);
        r.setCostMs(costMs);
        return r;
    }
}
