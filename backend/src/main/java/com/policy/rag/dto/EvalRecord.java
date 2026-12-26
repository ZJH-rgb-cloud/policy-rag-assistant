package com.policy.rag.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.List;

/**
 * 单条 A/B 对比评估记录（2026-12-26 评测重建）。
 *
 * 同一条记录同时保存 A / B 两线的：
 *  - 检索结果：命中文档 key、Recall@3、检索耗时
 *  - 生成结果：答案、是否拒答、要点覆盖率、是否判对、生成耗时
 *  - 缓存验证：冷启动是否命中、热缓存复测是否命中及查询耗时
 *  - 人工抽检：aScore / bScore（自动判分为 aCorrect / bCorrect，人工分导出 CSV 时留空）
 *
 * 字段使用显式 @JsonProperty，避免 Jackson 把 getARetrievedDocs 输出成 aretrievedDocs。
 */
@Data
public class EvalRecord {

    // ---------- 题目元信息 ----------
    @JsonProperty("id")
    private String id;
    @JsonProperty("category")
    private String category;
    @JsonProperty("answerable")
    private Boolean answerable;
    @JsonProperty("question")
    private String question;
    @JsonProperty("expectedDocs")
    private List<String> expectedDocs;
    @JsonProperty("referenceAnswer")
    private String referenceAnswer;

    // ---------- 线路 A：硅基流动远程 ----------
    @JsonProperty("aRetrievedDocs")
    private List<String> aRetrievedDocs;
    @JsonProperty("aRecallAt3")
    private Double aRecallAt3;
    @JsonProperty("aRefused")
    private Boolean aRefused;
    @JsonProperty("aFactCoverage")
    private Double aFactCoverage;
    @JsonProperty("aCorrect")
    private Boolean aCorrect;
    @JsonProperty("aSearchMs")
    private long aSearchMs;
    @JsonProperty("aGenMs")
    private long aGenMs;
    @JsonProperty("aTotalMs")
    private long aTotalMs;
    @JsonProperty("aAnswer")
    private String aAnswer;
    @JsonProperty("aError")
    private String aError;
    @JsonProperty("aColdCacheHit")
    private Boolean aColdCacheHit;
    @JsonProperty("aWarmCacheHit")
    private Boolean aWarmCacheHit;
    @JsonProperty("aWarmCacheMs")
    private Long aWarmCacheMs;

    // ---------- 线路 B：Ollama 本地 ----------
    @JsonProperty("bRetrievedDocs")
    private List<String> bRetrievedDocs;
    @JsonProperty("bRecallAt3")
    private Double bRecallAt3;
    @JsonProperty("bRefused")
    private Boolean bRefused;
    @JsonProperty("bFactCoverage")
    private Double bFactCoverage;
    @JsonProperty("bCorrect")
    private Boolean bCorrect;
    @JsonProperty("bSearchMs")
    private long bSearchMs;
    @JsonProperty("bGenMs")
    private long bGenMs;
    @JsonProperty("bTotalMs")
    private long bTotalMs;
    @JsonProperty("bAnswer")
    private String bAnswer;
    @JsonProperty("bError")
    private String bError;
    @JsonProperty("bColdCacheHit")
    private Boolean bColdCacheHit;
    @JsonProperty("bWarmCacheHit")
    private Boolean bWarmCacheHit;
    @JsonProperty("bWarmCacheMs")
    private Long bWarmCacheMs;

    // ---------- 人工抽检（导出 CSV 时留空，可后续填 0~5 分） ----------
    @JsonProperty("aScore")
    private Integer aScore;
    @JsonProperty("bScore")
    private Integer bScore;
}
