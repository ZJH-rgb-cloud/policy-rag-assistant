package com.policy.rag.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.policy.rag.config.SiliconFlowProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 硅基流动 API 封装：Embedding（文本转向量）+ LLM（大模型问答）
 * 使用 JDK 原生 HttpClient，无需引入第三方 HTTP 依赖
 */
@Component
public class SiliconFlowClient {

    private static final Logger log = LoggerFactory.getLogger(SiliconFlowClient.class);

    /** 单次请求超时时间（秒）：embedding / chat 共用 */
    private static final long REQUEST_TIMEOUT_SECONDS = 60;
    /** 超时或瞬时网络错误时的最大尝试次数（含首次） */
    private static final int MAX_ATTEMPTS = 2;

    private final SiliconFlowProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;

    public SiliconFlowClient(SiliconFlowProperties props) {
        this.props = props;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                // 固定 HTTP/1.1：HTTP/2 连接复用偶尔会出现请求卡住不返回
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * 把一段文本转成向量（BGE-M3 输出 1024 维）
     */
    public List<Float> embed(String text) {
        List<List<Float>> result = embedBatch(List.of(text));
        return result.isEmpty() ? List.of() : result.get(0);
    }

    /**
     * 批量把文本转成向量
     */
    public List<List<Float>> embedBatch(List<String> texts) {
        try {
            Map<String, Object> body = Map.of(
                    "model", props.getEmbeddingModel(),
                    "input", texts
            );
            String resp = post("/embeddings", body);
            JsonNode root = objectMapper.readTree(resp);
            JsonNode data = root.path("data");
            List<List<Float>> vectors = new ArrayList<>();
            for (JsonNode item : data) {
                JsonNode arr = item.path("embedding");
                List<Float> vec = new ArrayList<>();
                arr.forEach(n -> vec.add(n.floatValue()));
                vectors.add(vec);
            }
            return vectors;
        } catch (Exception e) {
            log.error("调用硅基流动 Embedding 接口失败: {}", e.getMessage(), e);
            throw new RuntimeException("文本向量化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 带上下文的大模型问答：把检索到的政策片段拼进 prompt
     *
     * @param question 用户问题
     * @param context  检索到的政策文本片段
     * @return 模型生成的回答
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
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", props.getLlmModel());
            body.put("messages", List.of(systemMsg, userMsg));
            body.put("max_tokens", 1024);
            body.put("temperature", 0.3);
            String model = props.getLlmModel() == null ? "" : props.getLlmModel();
            if (model.contains("Qwen3") || model.contains("DeepSeek") || model.contains("GLM")) {
                // Qwen3 / DeepSeek / GLM 等系列默认开启思考（reasoning_content），政策问答只需要最终答案，关闭以降低延迟
                body.put("enable_thinking", false);
            }

            String resp = post("/chat/completions", body);
            JsonNode root = objectMapper.readTree(resp);
            return root.path("choices").path(0).path("message").path("content").asText("");
        } catch (Exception e) {
            log.error("调用硅基流动对话接口失败: {}", e.getMessage(), e);
            throw new RuntimeException("大模型问答失败: " + e.getMessage(), e);
        }
    }

    /**
     * 通用 POST 请求：硬超时 + 失败重试一次。
     * 说明：JDK HttpClient 的 send() 在个别网络抖动下会卡住不返回（已踩过一次坑），
     * 这里改用 sendAsync().get(超时) 做硬兜底，超时/异常自动重试一次，避免评估或问答被永久挂起。
     */
    private String post(String path, Map<String, Object> body) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(props.getBaseUrl() + path))
                .header("Authorization", "Bearer " + props.getApiKey())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        Exception lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                CompletableFuture<HttpResponse<String>> future =
                        httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                HttpResponse<String> response;
                try {
                    response = future.get(REQUEST_TIMEOUT_SECONDS + 5, TimeUnit.SECONDS);
                } catch (TimeoutException te) {
                    future.cancel(true);
                    throw new TimeoutException("请求硅基流动超时（" + (REQUEST_TIMEOUT_SECONDS + 5) + "s）: " + path);
                }
                if (response.statusCode() != 200) {
                    throw new RuntimeException("HTTP " + response.statusCode() + ": " + response.body());
                }
                return response.body();
            } catch (Exception e) {
                lastError = e;
                log.warn("调用硅基流动 {} 第 {}/{} 次失败: {}", path, attempt, MAX_ATTEMPTS, e.getMessage());
                if (attempt < MAX_ATTEMPTS) {
                    Thread.sleep(800L);
                }
            }
        }
        throw lastError;
    }
}
