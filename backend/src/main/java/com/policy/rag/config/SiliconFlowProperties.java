package com.policy.rag.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 硅基流动 API 配置，对应 application.yml 中的 siliconflow 节点
 */
@Component
@ConfigurationProperties(prefix = "siliconflow")
public class SiliconFlowProperties {

    /** API 密钥 */
    private String apiKey;

    /** 对话大模型 ID */
    private String llmModel;

    /** 向量模型 ID */
    private String embeddingModel;

    /** 接口基础地址（固定值） */
    private String baseUrl = "https://api.siliconflow.cn/v1";

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getLlmModel() {
        return llmModel;
    }

    public void setLlmModel(String llmModel) {
        this.llmModel = llmModel;
    }

    public String getEmbeddingModel() {
        return embeddingModel;
    }

    public void setEmbeddingModel(String embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }
}
