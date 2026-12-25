package com.policy.rag.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 线路 B 专用 Qdrant 配置，对应 application.yml 中的 qdrant-b 节点。
 * 与 A 线（qdrant.policy_docs）分开，便于对比实验数据隔离。
 */
@Component
@ConfigurationProperties(prefix = "qdrant-b")
public class QdrantBProperties {

    private String host = "localhost";

    /** 统一使用已验证跑通的 REST 端口 6333（清单里的 6334 是 gRPC 端口，配不上） */
    private Integer port = 6333;

    /** B 线独立集合名 */
    private String collectionName = "policy_doc_b";

    /** nomic-embed-text 向量维度 */
    private Integer vectorSize = 768;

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

    public Integer getVectorSize() {
        return vectorSize;
    }

    public void setVectorSize(Integer vectorSize) {
        this.vectorSize = vectorSize;
    }
}
