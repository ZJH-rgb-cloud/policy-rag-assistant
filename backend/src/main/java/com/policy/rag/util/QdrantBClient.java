package com.policy.rag.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.policy.rag.config.QdrantBProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 线路 B 专用 Qdrant 向量库封装。
 * 与 A 线的 QdrantClient 完全隔离：独立集合（policy_doc_b）、独立向量维度（768），
 * 但同样走已验证跑通的 REST 6333 端口。
 */
@Component
public class QdrantBClient {

    private static final Logger log = LoggerFactory.getLogger(QdrantBClient.class);

    private final QdrantBProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;
    private final String baseUrl;

    public QdrantBClient(QdrantBProperties props) {
        this.props = props;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.baseUrl = "http://" + props.getHost() + ":" + props.getPort();
    }

    /**
     * 确保集合存在，不存在则创建（Cosine 相似度，维度取配置）
     */
    public void ensureCollection() {
        try {
            String url = baseUrl + "/collections/" + props.getCollectionName();
            HttpRequest check = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(check, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                log.info("Qdrant B 线集合 {} 已存在", props.getCollectionName());
                return;
            }
            Map<String, Object> body = Map.of(
                    "vectors", Map.of("size", props.getVectorSize(), "distance", "Cosine")
            );
            send("PUT", url, body);
            log.info("Qdrant B 线集合 {} 创建成功（维度 {}）", props.getCollectionName(), props.getVectorSize());
        } catch (Exception e) {
            log.error("检查/创建 B 线 Qdrant 集合失败: {}", e.getMessage(), e);
            throw new RuntimeException("B 线 Qdrant 集合初始化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 插入一条向量点（带 payload 元数据）
     */
    public void upsertPoint(long id, List<Float> vector, Map<String, Object> payload) {
        Map<String, Object> point = new HashMap<>();
        point.put("id", id);
        point.put("vector", vector);
        point.put("payload", payload);
        Map<String, Object> body = Map.of("points", List.of(point));
        try {
            send("PUT", baseUrl + "/collections/" + props.getCollectionName() + "/points?wait=true", body);
        } catch (Exception e) {
            throw new RuntimeException("B 线插入向量失败: " + e.getMessage(), e);
        }
    }

    /**
     * 相似度检索：返回最相关的 topK 个文本片段
     */
    public List<String> search(List<Float> queryVector, int topK) {
        try {
            Map<String, Object> body = Map.of(
                    "vector", queryVector,
                    "limit", topK,
                    "with_payload", true
            );
            String url = baseUrl + "/collections/" + props.getCollectionName() + "/points/search";
            String resp = send("POST", url, body);
            JsonNode root = objectMapper.readTree(resp);
            JsonNode result = root.path("result");
            List<String> contents = new ArrayList<>();
            for (JsonNode item : result) {
                String content = item.path("payload").path("content").asText("");
                if (!content.isBlank()) {
                    contents.add(content);
                }
            }
            return contents;
        } catch (Exception e) {
            log.error("B 线 Qdrant 检索失败: {}", e.getMessage(), e);
            throw new RuntimeException("B 线向量检索失败: " + e.getMessage(), e);
        }
    }

    /**
     * 评估用：相似度检索，同时返回文本片段与相似度分数（topK）。
     *
     * @return 每个元素为 [content, score]
     */
    public List<Map<String, Object>> searchWithScores(List<Float> queryVector, int topK) {
        try {
            Map<String, Object> body = Map.of(
                    "vector", queryVector,
                    "limit", topK,
                    "with_payload", true
            );
            String url = baseUrl + "/collections/" + props.getCollectionName() + "/points/search";
            String resp = send("POST", url, body);
            JsonNode result = objectMapper.readTree(resp).path("result");
            List<Map<String, Object>> hits = new ArrayList<>();
            for (JsonNode item : result) {
                String content = item.path("payload").path("content").asText("");
                double score = item.path("score").asDouble(0.0);
                if (!content.isBlank()) {
                    Map<String, Object> hit = new HashMap<>();
                    hit.put("content", content);
                    hit.put("score", score);
                    // 2026-12-26：评测用，按 docKey 计算 Recall@3（没有时为空串）
                    hit.put("docKey", item.path("payload").path("docKey").asText(""));
                    hits.add(hit);
                }
            }
            return hits;
        } catch (Exception e) {
            log.error("B线 Qdrant 带分数检索失败: {}", e.getMessage(), e);
            throw new RuntimeException("B线向量检索失败: " + e.getMessage(), e);
        }
    }

    /** 清空集合内的全部向量点（评估前重置用） */
    public void clearCollection() {
        try {
            String url = baseUrl + "/collections/" + props.getCollectionName() + "/points/delete?wait=true";
            send("POST", url, Map.of("filter", Map.of()));
            log.info("B线集合 {} 已清空", props.getCollectionName());
        } catch (Exception e) {
            log.error("B线清空集合失败: {}", e.getMessage(), e);
            throw new RuntimeException("B线清空集合失败: " + e.getMessage(), e);
        }
    }

    /** 获取集合内的向量点数量 */
    public long countPoints() {
        try {
            String url = baseUrl + "/collections/" + props.getCollectionName();
            HttpRequest req = HttpRequest.newBuilder().uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10)).GET().build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            return objectMapper.readTree(resp.body()).path("result").path("points_count").asLong(0);
        } catch (Exception e) {
            log.error("B线统计点数失败: {}", e.getMessage(), e);
            return -1;
        }
    }

    /**
     * 通用请求发送
     */
    private String send(String method, String url, Map<String, Object> body) throws Exception {
        String json = body == null ? "" : objectMapper.writeValueAsString(body);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json");
        switch (method) {
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(json));
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(json));
            case "DELETE" -> builder.DELETE();
            default -> builder.GET();
        }
        HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw new RuntimeException("Qdrant HTTP " + response.statusCode() + ": " + response.body());
        }
        return response.body();
    }
}
