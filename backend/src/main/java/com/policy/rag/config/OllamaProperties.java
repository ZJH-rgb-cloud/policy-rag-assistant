package com.policy.rag.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Ollama 本地模型配置，对应 application.yml 中的 ollama 节点（线路 B）
 */
@Component
@ConfigurationProperties(prefix = "ollama")
public class OllamaProperties {

    /** Ollama 服务地址 */
    private String host = "http://localhost:11434";

    /** 本地向量模型：nomic-embed-text（768 维） */
    private String embedModel = "nomic-embed-text";

    /** 本地生成模型：qwen:7b */
    private String llmModel = "qwen:7b";

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public String getEmbedModel() {
        return embedModel;
    }

    public void setEmbedModel(String embedModel) {
        this.embedModel = embedModel;
    }

    public String getLlmModel() {
        return llmModel;
    }

    public void setLlmModel(String llmModel) {
        this.llmModel = llmModel;
    }
}
