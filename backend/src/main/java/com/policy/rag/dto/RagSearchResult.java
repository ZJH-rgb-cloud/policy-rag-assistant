package com.policy.rag.dto;

import lombok.Data;

import java.util.List;

/**
 * 检索阶段结果（评估模块用）：只包含召回，不含大模型生成。
 * 用于把「检索耗时」与「生成耗时」拆开统计，便于论文对比实验。
 */
@Data
public class RagSearchResult {
    /** 测试问题 */
    private String question;
    /** 检索耗时（毫秒），含问题向量化 + 向量库召回 */
    private long searchCostMs;
    /** 召回的文本片段（topK） */
    private List<String> chunks;
    /** 召回片段对应的相似度分数（与 chunks 一一对应，可能为空） */
    private List<Double> scores;
}
