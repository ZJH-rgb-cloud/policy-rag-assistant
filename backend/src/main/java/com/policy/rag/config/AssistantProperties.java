package com.policy.rag.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 智能助手配置（2026-12-23 新增），对应 application.yml 的 app.assistant 节点。
 * 模型与联网搜索均走阿里云百炼（DashScope 原生接口）；与原有 A/B 两条 RAG 线路互不影响。
 */
@Component
@ConfigurationProperties(prefix = "app.assistant")
public class AssistantProperties {

    /** 阿里云百炼 API Key（在百炼控制台创建；不对外提供） */
    private String apiKey;

    /** 百炼接口域名（不含 /api/v1 路径） */
    private String baseUrl = "https://dashscope.aliyuncs.com";

    /** 助手模型（实测 qwen-plus-latest 支持原生联网搜索且返回来源链接；可换 qwen-flash 省钱） */
    private String model = "qwen-plus-latest";

    /** 自动模式下判定“本地命中”的最低相似度（top1 分数） */
    private double localTopScore = 0.55;

    /** 多轮记忆：自动模式携带最近 N 轮（一问一答算一轮） */
    private int historyTurns = 3;

    /** 联网搜索结果最多返回几条来源链接 */
    private int webTopN = 5;

    /** 通用直答最大输出 tokens */
    private int maxTokens = 900;

    /** 通用直答温度 */
    private double temperature = 0.5;

    /** 单次请求超时（毫秒） */
    private long timeoutMs = 45000;

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }

    public double getLocalTopScore() { return localTopScore; }
    public void setLocalTopScore(double localTopScore) { this.localTopScore = localTopScore; }

    public int getHistoryTurns() { return historyTurns; }
    public void setHistoryTurns(int historyTurns) { this.historyTurns = historyTurns; }

    public int getWebTopN() { return webTopN; }
    public void setWebTopN(int webTopN) { this.webTopN = webTopN; }

    public int getMaxTokens() { return maxTokens; }
    public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }

    public double getTemperature() { return temperature; }
    public void setTemperature(double temperature) { this.temperature = temperature; }

    public long getTimeoutMs() { return timeoutMs; }
    public void setTimeoutMs(long timeoutMs) { this.timeoutMs = timeoutMs; }
}
