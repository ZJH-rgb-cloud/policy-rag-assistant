package com.policy.rag.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Qdrant 向量库配置，对应 application.yml 中的 qdrant 节点
 */
@Component
@ConfigurationProperties(prefix = "qdrant")
public class QdrantProperties {

    private String host = "localhost";

    private Integer port = 6333;

    private String collectionName = "policy_docs";

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public Integer getPort() {
        return port;
    }

    public void setPort(Integer port) {
        this.port = port;
    }

    public String getCollectionName() {
        return collectionName;
    }

    public void setCollectionName(String collectionName) {
        this.collectionName = collectionName;
    }
}
