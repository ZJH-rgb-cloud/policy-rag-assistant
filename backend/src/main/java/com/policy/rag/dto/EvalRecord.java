package com.policy.rag.dto;

import lombok.Data;

/**
 * 单条 A/B 对比评估记录。
 * aScore / bScore 为人工打分字段（导出 CSV 时留空，答辩前自行填写 0~5 分）。
 */
@Data
public class EvalRecord {
    private String question;

    // ---------- 线路 A：硅基流动远程 ----------
    /** 检索耗时（毫秒） */
    private long aSearchMs;
    /** 生成耗时（毫秒） */
    private long aGenMs;
    /** 完整问答耗时（毫秒）= 检索 + 生成 + 其他开销 */
    private long aTotalMs;
    private String aAnswer;

    // ---------- 线路 B：Ollama 本地 ----------
    private long bSearchMs;
    private long bGenMs;
    private long bTotalMs;
    private String bAnswer;

    // ---------- 人工打分（后续填写） ----------
    private Integer aScore;
    private Integer bScore;
}
