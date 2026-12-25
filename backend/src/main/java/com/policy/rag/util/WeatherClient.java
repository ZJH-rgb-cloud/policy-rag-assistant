package com.policy.rag.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 天气查询工具（2026-12-23 新增，借鉴小智 WeatherService 的免费数据源方案）。
 *
 * 数据源全部免费、无需 API Key：
 *  - 主源：Open-Meteo（地理编码 + 实时天气）
 *  - 备源：wttr.in（format=j1）
 * 失败时明确说“接口不可用”，绝不编造天气。
 */
@Component
public class WeatherClient {

    private static final Logger log = LoggerFactory.getLogger(WeatherClient.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_ATTEMPTS = 2;

    private static final Map<Integer, String> WEATHER_CODES = Map.ofEntries(
            Map.entry(0, "晴"), Map.entry(1, "大部晴朗"), Map.entry(2, "局部多云"),
            Map.entry(3, "阴"), Map.entry(45, "有雾"), Map.entry(48, "雾凇"),
            Map.entry(51, "小毛毛雨"), Map.entry(53, "毛毛雨"), Map.entry(55, "强毛毛雨"),
            Map.entry(61, "小雨"), Map.entry(63, "中雨"), Map.entry(65, "大雨"),
            Map.entry(71, "小雪"), Map.entry(73, "中雪"), Map.entry(75, "大雪"),
            Map.entry(80, "阵雨"), Map.entry(81, "强阵雨"), Map.entry(82, "暴雨"),
            Map.entry(95, "雷阵雨"), Map.entry(96, "雷阵雨伴冰雹"), Map.entry(99, "强雷阵雨伴冰雹")
    );

    private static final Map<String, String> WRTR_DESC_ZH = Map.ofEntries(
            Map.entry("Sunny", "晴"), Map.entry("Clear", "晴"), Map.entry("Partly cloudy", "局部多云"),
            Map.entry("Cloudy", "多云"), Map.entry("Overcast", "阴"), Map.entry("Mist", "有雾"),
            Map.entry("Fog", "有雾"), Map.entry("Haze", "霾"), Map.entry("Light rain", "小雨"),
            Map.entry("Moderate rain", "中雨"), Map.entry("Heavy rain", "大雨"),
            Map.entry("Light drizzle", "小毛毛雨"), Map.entry("Rain", "雨"),
            Map.entry("Thundery outbreaks possible", "可能有雷阵雨"), Map.entry("Light snow", "小雪"),
            Map.entry("Snow", "雪"), Map.entry("Blizzard", "暴风雪")
    );

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    /** 城市 → 经纬度缓存（查不到也缓存，避免重复打地理编码接口） */
    private final Map<String, double[]> geoCache = new ConcurrentHashMap<>();

    /** 天气查询结果：ok=false 时 text 为失败说明 */
    public record WeatherResult(boolean ok, String text, String source) {}

    /**
     * 查询城市天气。
     *
     * @param dayOffset 0=当前实时天气；1=明天；2=后天；3=大后天（后三者走 Open-Meteo 逐日预报）
     */
    public WeatherResult weather(String city, int dayOffset) {
        if (city == null || city.isBlank()) {
            return new WeatherResult(false, "缺少城市信息：请提供要查询的城市名称。", "");
        }
        if (dayOffset >= 1) {
            return forecast(city, dayOffset);
        }
        try {
            double[] geo = geocode(city);
            if (geo == null) {
                return new WeatherResult(false, "没有找到城市“" + city + "”的地理位置，请检查城市名是否正确。", "");
            }
            String url = String.format(
                    "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f"
                            + "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m"
                            + "&timezone=Asia%%2FShanghai",
                    geo[0], geo[1]);
            JsonNode current = get(url).path("current");
            if (!current.isMissingNode()) {
                String desc = WEATHER_CODES.getOrDefault(current.path("weather_code").asInt(), "未知天气");
                String text = String.format("%s当前天气：%s，气温 %.1f℃，相对湿度 %d%%，风速 %.1f km/h。",
                        city, desc,
                        current.path("temperature_2m").asDouble(),
                        current.path("relative_humidity_2m").asInt(),
                        current.path("wind_speed_10m").asDouble());
                return new WeatherResult(true, text, "Open-Meteo");
            }
        } catch (Exception e) {
            log.warn("[天气] Open-Meteo 失败 city={}：{}，尝试备用源 wttr.in", city, e.getMessage());
        }
        try {
            return wttr(city);
        } catch (Exception e) {
            log.error("[天气] 主备源均失败 city={}：{}", city, e.getMessage());
            return new WeatherResult(false, "天气接口暂时不可用（主备数据源均连接失败），请稍后重试。", "");
        }
    }

    /** 未来 1~3 天预报（Open-Meteo daily） */
    private WeatherResult forecast(String city, int dayOffset) {
        String label = dayOffset == 1 ? "明天" : (dayOffset == 2 ? "后天" : "未来第 " + dayOffset + " 天");
        try {
            double[] geo = geocode(city);
            if (geo == null) {
                return new WeatherResult(false, "没有找到城市“" + city + "”的地理位置，请检查城市名是否正确。", "");
            }
            int days = Math.min(dayOffset, 6) + 1;
            String url = String.format(
                    "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f"
                            + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"
                            + "&forecast_days=%d&timezone=Asia%%2FShanghai",
                    geo[0], geo[1], days);
            JsonNode daily = get(url).path("daily");
            if (daily.path("time").size() > dayOffset) {
                String date = daily.path("time").get(dayOffset).asText("");
                String desc = WEATHER_CODES.getOrDefault(daily.path("weather_code").get(dayOffset).asInt(), "未知天气");
                double max = daily.path("temperature_2m_max").get(dayOffset).asDouble();
                double min = daily.path("temperature_2m_min").get(dayOffset).asDouble();
                int rain = daily.path("precipitation_probability_max").get(dayOffset).asInt();
                String text = String.format("%s%s（%s）天气预报：%s，气温 %.1f℃ ~ %.1f℃，最大降水概率 %d%%。",
                        city, label, date, desc, min, max, rain);
                return new WeatherResult(true, text, "Open-Meteo 逐日预报");
            }
            return new WeatherResult(false, "天气预报接口没有返回该日期的数据，请稍后重试。", "");
        } catch (Exception e) {
            log.error("[天气] 预报失败 city={} day={}：{}", city, dayOffset, e.getMessage());
            return new WeatherResult(false, "天气预报接口暂时不可用，请稍后重试。", "");
        }
    }

    private WeatherResult wttr(String city) throws Exception {
        String url = "https://wttr.in/" + URLEncoder.encode(city, StandardCharsets.UTF_8) + "?format=j1";
        JsonNode current = get(url).path("current_condition").path(0);
        if (current.isMissingNode()) {
            throw new IllegalStateException("wttr.in 未返回天气数据");
        }
        String raw = current.path("weatherDesc").path(0).path("value").asText("未知");
        String desc = WRTR_DESC_ZH.getOrDefault(raw, raw);
        String text = String.format("%s当前天气：%s，气温 %s℃，相对湿度 %s%%，风速 %s km/h。",
                city, desc,
                current.path("temp_C").asText("?"),
                current.path("humidity").asText("?"),
                current.path("windspeedKmph").asText("?"));
        return new WeatherResult(true, text, "wttr.in（备用源）");
    }

    /** 地理编码：城市名 → [纬度, 经度]；查不到返回 null */
    private double[] geocode(String city) throws Exception {
        if (geoCache.containsKey(city)) {
            double[] cached = geoCache.get(city);
            return cached.length == 0 ? null : cached;
        }
        String url = "https://geocoding-api.open-meteo.com/v1/search?name="
                + URLEncoder.encode(city, StandardCharsets.UTF_8)
                + "&count=1&language=zh&format=json";
        JsonNode first = get(url).path("results").path(0);
        if (first.isMissingNode()) {
            geoCache.put(city, new double[0]);
            return null;
        }
        double[] geo = {first.path("latitude").asDouble(), first.path("longitude").asDouble()};
        geoCache.put(city, geo);
        return geo;
    }

    /** GET + 硬超时 + 重试一次 */
    private JsonNode get(String url) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(TIMEOUT)
                        .GET()
                        .build();
                CompletableFuture<HttpResponse<String>> future =
                        httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                HttpResponse<String> response;
                try {
                    response = future.get(TIMEOUT.toMillis() + 2000, TimeUnit.MILLISECONDS);
                } catch (TimeoutException te) {
                    future.cancel(true);
                    throw new TimeoutException("请求天气接口超时");
                }
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException("HTTP " + response.statusCode());
                }
                return objectMapper.readTree(response.body());
            } catch (Exception e) {
                last = e;
                log.warn("[天气] 第 {} 次请求失败：{}", attempt, e.getMessage());
                if (attempt < MAX_ATTEMPTS) {
                    Thread.sleep(400L);
                }
            }
        }
        throw last;
    }
}
