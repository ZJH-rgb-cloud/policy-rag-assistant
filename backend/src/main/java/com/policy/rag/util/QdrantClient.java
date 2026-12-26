package com.policy.rag.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.policy.rag.config.QdrantProperties;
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
 * Qdrant 向量库封装：创建集合、插入向量、相似度检索
 * 直接调用 Qdrant REST API（6333 端口），无需额外 SDK
 */
@Component
public class QdrantClient {

    private static final Logger log = LoggerFactory.getLogger(QdrantClient.class);

    /** BGE-M3 向量维度 */
    public static final int VECTOR_SIZE = 1024;

    private final QdrantProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;
    private final String baseUrl;

    public QdrantClient(QdrantProperties props) {
        this.props = props;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.baseUrl = "http://" + props.getHost() + ":" + props.getPort();
    }

    /**
     * 确保集合存在，不存在则创建（Cosine 相似度）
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
                log.info("Qdrant 集合 {} 已存在", props.getCollectionName());
                return;
            }
            Map<String, Object> body = Map.of(
                    "vectors", Map.of("size", VECTOR_SIZE, "distance", "Cosine")
            );
            send("PUT", url, body);
            log.info("Qdrant 集合 {} 创建成功", props.getCollectionName());
        } catch (Exception e) {
            log.error("检查/创建 Qdrant 集合失败: {}", e.getMessage(), e);
            throw new RuntimeException("Qdrant 集合初始化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 插入一条向量点（带 payload 元数据）
     *
     * @param id      唯一 ID（用文档分块的自增 ID）
     * @param vector  1024 维向量
     * @param payload 元数据，必须含 docId / docName / content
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
            throw new RuntimeException("插入向量失败: " + e.getMessage(), e);
        }
    }

    /**
     * 相似度检索：返回最相关的 topK 个文本片段
     *
     * @param queryVector 问题向量
     * @param topK        返回条数
     * @return 政策文本片段列表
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
            log.error("Qdrant 检索失败: {}", e.getMessage(), e);
            throw new RuntimeException("向量检索失败: " + e.getMessage(), e);
        }
    }

    /**
     * 评估用：相似度检索，同时返回文本片段与相似度分数（topK）。
     * Qdrant 默认按相似度降序返回，score 越大越相关。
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
                    // 2026-12-23：给智能助手展示来源用（纯文本入库没有 docName 时给默认值）
                    hit.put("docName", item.path("payload").path("docName").asText("政策文本片段"));
                    // 2026-12-26：评测用，按 docKey 计算 Recall@3（普通入库没有 docKey 时为空串）
                    hit.put("docKey", item.path("payload").path("docKey").asText(""));
                    hits.add(hit);
                }
            }
            return hits;
        } catch (Exception e) {
            log.error("A线 Qdrant 带分数检索失败: {}", e.getMessage(), e);
            throw new RuntimeException("向量检索失败: " + e.getMessage(), e);
        }
    }

    /**
     * 按文档 ID 删除该文档的所有向量
     */
    public void deleteByDocId(long docId) {
        try {
            Map<String, Object> condition = Map.of(
                    "key", "docId",
                    "match", Map.of("value", docId)
            );
            Map<String, Object> body = Map.of(
                    "filter", Map.of("must", List.of(condition))
            );
            String url = baseUrl + "/collections/" + props.getCollectionName() + "/points/delete?wait=true";
            send("POST", url, body);
        } catch (Exception e) {
            log.error("删除 Qdrant 向量失败: {}", e.getMessage(), e);
            throw new RuntimeException("删除向量失败: " + e.getMessage(), e);
        }
    }

    /** 清空集合内的全部向量点（评估前重置用） */
    public void clearCollection() {
        try {
            String url = baseUrl + "/collections/" + props.getCollectionName() + "/points/delete?wait=true";
            send("POST", url, Map.of("filter", Map.of()));
            log.info("A线集合 {} 已清空", props.getCollectionName());
        } catch (Exception e) {
            log.error("A线清空集合失败: {}", e.getMessage(), e);
            throw new RuntimeException("A线清空集合失败: " + e.getMessage(), e);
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
            log.error("A线统计点数失败: {}", e.getMessage(), e);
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
                .timeout(Duration.ofSeconds(30))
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
