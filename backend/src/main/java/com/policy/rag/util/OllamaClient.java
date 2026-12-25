package com.policy.rag.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.policy.rag.config.OllamaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Ollama 本地模型封装（线路 B）：Embedding（文本转向量）+ 大模型问答。
 * 直接调用 Ollama 原生 REST API（11434 端口），与 SiliconFlowClient 风格一致，
 * 无需引入 ollama4j SDK，避免 SDK 版本与 Ollama 服务版本的兼容问题。
 *
 * 关键接口：
 *  - POST /api/embed       新版本批量向量化，返回 {"embeddings":[[...]]}
 *  - POST /api/embeddings  旧版本单条向量化，返回 {"embedding":[...]}
 *  - POST /api/chat        对话生成，返回 {"message":{"content":"..."}}
 *  - GET  /api/tags        查看已安装模型
 */
@Component
public class OllamaClient {

    private static final Logger log = LoggerFactory.getLogger(OllamaClient.class);

    private final OllamaProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;

    public OllamaClient(OllamaProperties props) {
        this.props = props;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * 把一段文本转成向量（nomic-embed-text 输出 768 维）
     */
    public List<Float> embed(String text) {
        List<List<Float>> result = embedBatch(List.of(text));
        return result.isEmpty() ? List.of() : result.get(0);
    }

    /**
     * 批量把文本转成向量。
     * 优先用新版 /api/embed；若返回为空则回退旧版 /api/embeddings 逐条调用。
     */
    public List<List<Float>> embedBatch(List<String> texts) {
        // 方案一：新版批量接口
        try {
            Map<String, Object> body = Map.of(
                    "model", props.getEmbedModel(),
                    "input", texts
            );
            String resp = post("/api/embed", body, 120);
            JsonNode embeddings = objectMapper.readTree(resp).path("embeddings");
            if (embeddings.isArray() && embeddings.size() > 0) {
                List<List<Float>> vectors = new ArrayList<>();
                for (JsonNode arr : embeddings) {
                    List<Float> vec = new ArrayList<>();
                    arr.forEach(n -> vec.add(n.floatValue()));
                    vectors.add(vec);
                }
                if (vectors.size() == texts.size()) {
                    return vectors;
                }
            }
        } catch (Exception e) {
            log.warn("新版 /api/embed 调用失败，回退旧版接口: {}", e.getMessage());
        }

        // 方案二：旧版单条接口，逐条调用
        try {
            List<List<Float>> vectors = new ArrayList<>();
            for (String text : texts) {
                Map<String, Object> body = Map.of(
                        "model", props.getEmbedModel(),
                        "prompt", text
                );
                String resp = post("/api/embeddings", body, 120);
                JsonNode arr = objectMapper.readTree(resp).path("embedding");
                List<Float> vec = new ArrayList<>();
                arr.forEach(n -> vec.add(n.floatValue()));
                vectors.add(vec);
            }
            return vectors;
        } catch (Exception e) {
            log.error("调用 Ollama Embedding 接口失败: {}", e.getMessage(), e);
            throw new RuntimeException("本地文本向量化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 带上下文的大模型问答：把检索到的政策片段拼进 prompt
     *
     * @param question 用户问题
     * @param context  检索到的政策文本片段
     * @return 本地模型生成的回答
     */
    public String chat(String question, String context) {
        try {
            String systemPrompt = "你是一个政策问答助手。请严格根据下面提供的政策内容回答用户问题。" +
                    "如果政策内容中没有相关信息，就回答“根据现有政策文件无法回答该问题”，不要编造。" +
                    "\n\n===== 政策内容 =====\n" +
                    (context == null ? "" : context) +
                    "\n===== 政策内容结束 =====\n";

            Map<String, Object> systemMsg = Map.of("role", "system", "content", systemPrompt);
            Map<String, Object> userMsg = Map.of("role", "user", "content", question);
            Map<String, Object> body = Map.of(
                    "model", props.getLlmModel(),
                    "messages", List.of(systemMsg, userMsg),
                    "stream", false
            );

            String resp = post("/api/chat", body, 300);
            JsonNode root = objectMapper.readTree(resp);
            return root.path("message").path("content").asText("");
        } catch (Exception e) {
            log.error("调用 Ollama 对话接口失败: {}", e.getMessage(), e);
            throw new RuntimeException("本地大模型问答失败: " + e.getMessage(), e);
        }
    }

    /**
     * 探测 Ollama 服务是否可用（GET /api/tags）
     */
    public boolean isAvailable() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(props.getHost() + "/api/tags"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 通用 POST 请求：sendAsync + get(超时) 做硬兜底，避免本地模型偶发卡住导致请求永久挂起。
     */
    private String post(String path, Map<String, Object> body, int timeoutSeconds) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(props.getHost() + path))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        CompletableFuture<HttpResponse<String>> future =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> response;
        try {
            response = future.get(timeoutSeconds + 5L, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            throw new TimeoutException("请求 Ollama 超时（" + (timeoutSeconds + 5) + "s）: " + path);
        }
        if (response.statusCode() != 200) {
            throw new RuntimeException("HTTP " + response.statusCode() + ": " + response.body());
        }
        return response.body();
    }
}
