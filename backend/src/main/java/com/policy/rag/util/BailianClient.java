package com.policy.rag.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.policy.rag.config.AssistantProperties;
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
 * 阿里云百炼（DashScope）原生文本生成接口封装（2026-12-23 新增）。
 *
 * 为什么不用 OpenAI 兼容接口：实测兼容接口开 enable_search 能联网，但返回里
 * 拿不到来源链接；原生接口 /api/v1/services/aigc/text-generation/generation 的
 * output.search_info.search_results 会带 title / url / site_name，前端才能附上参考链接。
 *
 * 两种调用：
 *  - chat(messages)：通用直答（不联网）
 *  - webSearch(messages)：强制联网搜索（forced_search + enable_source）
 */
@Component
public class BailianClient {

    private static final Logger log = LoggerFactory.getLogger(BailianClient.class);
    private static final String PATH = "/api/v1/services/aigc/text-generation/generation";
    private static final int MAX_ATTEMPTS = 2;

    private final AssistantProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;

    public BailianClient(AssistantProperties props) {
        this.props = props;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /** 来源链接 */
    public record Link(String title, String url, String site) {}

    /** 调用结果 */
    public record ChatResult(String content, List<Link> links) {}

    /** API Key 是否已配置 */
    public boolean available() {
        return props.getApiKey() != null && !props.getApiKey().isBlank();
    }

    public String model() {
        return props.getModel();
    }

    /** 通用直答（不联网） */
    public ChatResult chat(List<Map<String, String>> messages) {
        return call(messages, false);
    }

    /** 强制联网搜索 */
    public ChatResult webSearch(List<Map<String, String>> messages) {
        return call(messages, true);
    }

    private ChatResult call(List<Map<String, String>> messages, boolean search) {
        if (!available()) {
            throw new IllegalStateException("未配置百炼 API Key（app.assistant.api-key）");
        }
        try {
            Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("result_format", "message");
            parameters.put("max_tokens", props.getMaxTokens());
            parameters.put("temperature", search ? 0.3 : props.getTemperature());
            if (search) {
                parameters.put("enable_search", true);
                Map<String, Object> searchOptions = new LinkedHashMap<>();
                searchOptions.put("forced_search", true);
                searchOptions.put("enable_source", true);
                parameters.put("search_options", searchOptions);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", props.getModel());
            body.put("input", Map.of("messages", messages));
            body.put("parameters", parameters);

            String resp = post(body);
            JsonNode root = objectMapper.readTree(resp);
            JsonNode code = root.path("code");
            if (!code.isMissingNode() && !code.isNull() && !code.asText("").isBlank()) {
                throw new RuntimeException("百炼接口返回错误：" + code.asText() + " " + root.path("message").asText(""));
            }
            JsonNode output = root.path("output");
            String content = output.path("choices").path(0).path("message").path("content").asText("");
            List<Link> links = new ArrayList<>();
            if (search) {
                for (JsonNode item : output.path("search_info").path("search_results")) {
                    String url = item.path("url").asText("");
                    String title = item.path("title").asText("");
                    if (url.isBlank() && title.isBlank()) {
                        continue;
                    }
                    links.add(new Link(title, url, item.path("site_name").asText("")));
                    if (links.size() >= props.getWebTopN()) {
                        break;
                    }
                }
            }
            return new ChatResult(content, links);
        } catch (Exception e) {
            log.error("[智能助手] 百炼调用失败（search={}）：{}", search, e.getMessage());
            throw new RuntimeException("智能助手模型调用失败：" + e.getMessage(), e);
        }
    }

    /** POST + 硬超时 + 失败重试一次 */
    private String post(Map<String, Object> body) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(props.getBaseUrl() + PATH))
                .header("Authorization", "Bearer " + props.getApiKey())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofMillis(props.getTimeoutMs()))
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        Exception lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                CompletableFuture<HttpResponse<String>> future =
                        httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                HttpResponse<String> response;
                try {
                    response = future.get(props.getTimeoutMs() + 5000, TimeUnit.MILLISECONDS);
                } catch (TimeoutException te) {
                    future.cancel(true);
                    throw new TimeoutException("请求百炼超时（" + (props.getTimeoutMs() / 1000 + 5) + "s）");
                }
                if (response.statusCode() != 200) {
                    throw new RuntimeException("HTTP " + response.statusCode() + ": " + abbreviate(response.body()));
                }
                return response.body();
            } catch (Exception e) {
                lastError = e;
                log.warn("[智能助手] 百炼请求第 {}/{} 次失败：{}", attempt, MAX_ATTEMPTS, e.getMessage());
                if (attempt < MAX_ATTEMPTS) {
                    Thread.sleep(600L);
                }
            }
        }
        throw lastError;
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
