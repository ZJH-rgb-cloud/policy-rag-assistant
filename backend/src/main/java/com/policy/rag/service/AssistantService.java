package com.policy.rag.service;

import com.policy.rag.config.AssistantProperties;
import com.policy.rag.dto.AskResult;
import com.policy.rag.dto.AssistantReply;
import com.policy.rag.dto.AssistantRequest;
import com.policy.rag.dto.SessionSummary;
import com.policy.rag.entity.ChatRecord;
import com.policy.rag.mapper.ChatRecordMapper;
import com.policy.rag.util.BailianClient;
import com.policy.rag.util.QdrantClient;
import com.policy.rag.util.SiliconFlowClient;
import com.policy.rag.util.WeatherClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 智能助手（2026-12-23 新增）：把「原来只认入库文档的 RAG」升级为「库内 RAG + 库外 AI 兜底」。
 *
 * 三种模式：
 *  - local 仅本地：等同原有 RagService（线路 A：bge-m3 + Qdrant + Redis 缓存 + DeepSeek-V4.1-Flash 引原文），
 *                  不联网、不用模型通用知识、不带多轮上下文；
 *  - auto  自动（默认）：先做本地检索，top1 相似度 ≥ 阈值 → 走本地 RAG 引原文（仅首轮无历史时缓存）；
 *                  未命中 → 意图路由：天气类调免费天气接口 / 政策·时效类走阿里云百炼联网搜索 /
 *                  其余由大模型通用知识直答（均带来源标签与多轮上下文）；
 *  - web   联网：强制走百炼联网搜索并附来源链接（失败自动降级为模型直答并标注）。
 *
 * 隔离承诺：不改动原有 /rag/ask、/rag/b/chat 与 /eval/** 的行为和评测数据；
 * 原有 A/B 面板、缓存统计、登录鉴权全部照旧。
 */
@Service
public class AssistantService {

    private static final Logger log = LoggerFactory.getLogger(AssistantService.class);

    private static final String GENERAL_SYSTEM =
            "你是「政策智能助手」。请用简洁、准确的中文回答用户问题：先给结论，再列要点，控制在 300 字以内。\n"
                    + "你具备通用知识，可以回答常识、概念、学习问题，也可以友好地回应闲聊。\n"
                    + "如果问题涉及具体政策、补贴、办理条件等时效性事项而你并不确定，请明确提醒以官方最新发布为准，不要编造数字、文号或条款。";

    private static final String WEB_SYSTEM =
            "你是「政策智能助手」，正在联网搜索。请优先依据系统提供的联网搜索结果回答用户问题："
                    + "先给结论，再列关键要点（金额、时间、条件务必准确），控制在 300 字以内。\n"
                    + "不要编造搜索结果里没有的事实；如果搜索结果信息不足或不一致，请如实说明并建议以官方发布为准。";

    private final AssistantProperties props;
    private final RagService ragService;
    private final SiliconFlowClient siliconFlowClient;
    private final QdrantClient qdrantClient;
    private final CacheService cacheService;
    private final ChatRecordMapper chatRecordMapper;
    private final IntentRouter router;
    private final BailianClient bailianClient;
    private final WeatherClient weatherClient;

    public AssistantService(AssistantProperties props, RagService ragService,
                            SiliconFlowClient siliconFlowClient, QdrantClient qdrantClient,
                            CacheService cacheService, ChatRecordMapper chatRecordMapper,
                            IntentRouter router, BailianClient bailianClient,
                            WeatherClient weatherClient) {
        this.props = props;
        this.ragService = ragService;
        this.siliconFlowClient = siliconFlowClient;
        this.qdrantClient = qdrantClient;
        this.cacheService = cacheService;
        this.chatRecordMapper = chatRecordMapper;
        this.router = router;
        this.bailianClient = bailianClient;
        this.weatherClient = weatherClient;
    }

    /**
     * 提问（2026-12-26 起必须带登录用户 userId）：
     * 写入的 chat_record 会记录 user_id，后续历史 / 会话列表 / 删除都只操作当前用户自己的记录。
     */
    public AssistantReply ask(AssistantRequest req, Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException("未登录或用户信息缺失");
        }
        if (req == null || req.getQuestion() == null || req.getQuestion().isBlank()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        String question = req.getQuestion().trim();
        if (question.length() > 800) {
            throw new IllegalArgumentException("问题过长，请控制在 800 字以内");
        }
        String mode = normalizeMode(req.getMode());
        String sessionId = normalizeSessionId(req.getSessionId());
        long start = System.currentTimeMillis();
        log.info("[智能助手] user={} session={} mode={} question={}", userId, sessionId, mode, question);

        if ("local".equals(mode)) {
            return localMode(question, sessionId, start, userId);
        }
        List<ChatRecord> history = loadHistory(sessionId, userId);
        if ("web".equals(mode)) {
            return webOrDegrade(question, sessionId, history, start, "web", userId);
        }
        return autoMode(question, sessionId, history, start, userId);
    }

    /** 查询当前用户某会话最近记录（时间正序），供前端刷新恢复；最多取 50 条用于侧栏切换会话 */
    public List<ChatRecord> history(String sessionId, Long userId) {
        if (blank(sessionId) || userId == null) {
            return List.of();
        }
        String sid = normalizeSessionId(sessionId);
        List<ChatRecord> list;
        try {
            list = chatRecordMapper.listBySession(userId, sid, 50);
        } catch (Exception e) {
            log.warn("[智能助手] 查询会话历史失败：{}", e.getMessage());
            return List.of();
        }
        List<ChatRecord> chrono = new ArrayList<>(list);
        Collections.reverse(chrono);
        return chrono;
    }

    /** 当前用户的会话列表（2026-12-26 起按 user_id 隔离）：最近活跃在前，带标题（首问）、轮数、最后时间 */
    public List<SessionSummary> sessions(int limit, Long userId) {
        if (userId == null) {
            return List.of();
        }
        int n = Math.max(1, Math.min(limit, 100));
        try {
            return chatRecordMapper.listSessions(userId, n);
        } catch (Exception e) {
            log.warn("[智能助手] 查询会话列表失败：{}", e.getMessage());
            return List.of();
        }
    }

    /** 删除当前用户的指定会话（不会删到其他用户的同名会话） */
    public int deleteSession(String sessionId, Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException("未登录或用户信息缺失");
        }
        if (blank(sessionId)) {
            throw new IllegalArgumentException("缺少会话 ID");
        }
        String sid = normalizeSessionId(sessionId);
        return chatRecordMapper.deleteBySession(userId, sid);
    }

    // ------------------------------------------------------------------ 三种模式

    private AssistantReply localMode(String question, String sessionId, long start, Long userId) {
        AskResult r = ragService.ask(question, sessionId, userId);
        AssistantReply rep = base(r.getAnswer(), sessionId, "local", r.isCacheHit(), elapsed(start));
        rep.setRoute("local");
        rep.setRouteLabel("本地政策库");
        rep.setNotice("仅本地模式：只检索已入库的政策文档并引用原文，不联网、不使用模型通用知识（与原「政策问答」同一条线路 A 链路）");
        return rep;
    }

    private AssistantReply autoMode(String question, String sessionId, List<ChatRecord> history,
                                    long start, Long userId) {
        boolean cacheable = history.isEmpty();

        // ① 仅首轮无历史时查 Redis（key 带模式，避免与“仅本地”串缓存）
        if (cacheable) {
            String cached = cacheService.get("assistant", "auto", question);
            if (cached != null) {
                AssistantReply rep = base(cached, sessionId, "auto", true, elapsed(start));
                rep.setRoute("local");
                rep.setRouteLabel("本地政策库");
                rep.setNotice("自动模式 · 缓存命中：此前已命中本地政策库，直接返回 Redis 缓存答案（未调用大模型）");
                return rep;
            }
        }

        // ② 本地检索 + 相似度门槛
        double threshold = props.getLocalTopScore();
        List<Map<String, Object>> hits = retrieveWithScores(question);
        if (!hits.isEmpty()) {
            double top = number(hits.get(0).get("score"));
            if (top >= threshold) {
                String context = hits.stream()
                        .map(h -> String.valueOf(h.getOrDefault("content", "")))
                        .collect(Collectors.joining("\n\n"));
                String answer = null;
                try {
                    answer = siliconFlowClient.chat(question, context);
                } catch (Exception e) {
                    log.warn("[智能助手] 本地命中但生成失败，改走兜底：{}", e.getMessage());
                }
                if (answer != null && !answer.isBlank() && !answer.contains("无法回答")) {
                    saveRecord(sessionId, userId, question, answer);
                    if (cacheable) {
                        cacheService.put("assistant", "auto", question, answer);
                    }
                    AssistantReply rep = base(answer, sessionId, "auto", false, elapsed(start));
                    rep.setRoute("local");
                    rep.setRouteLabel("本地政策库");
                    rep.setSources(toSources(hits));
                    rep.setNotice(String.format(
                            "自动模式 · 命中本地政策库（最高相似度 %.3f ≥ 阈值 %.2f），已引用入库原文作答",
                            top, threshold));
                    return rep;
                }
            }
        }

        // ③ 未命中：意图路由
        IntentRouter.Intent intent = router.route(question);
        log.info("[智能助手] 本地未命中（top={}，阈值={}），路由结果={}", hits.isEmpty() ? "无" : hits.get(0).get("score"), threshold, intent);
        if (intent == IntentRouter.Intent.WEATHER) {
            return weatherReply(question, sessionId, history, start, userId);
        }
        if (intent == IntentRouter.Intent.WEB) {
            return webOrDegrade(question, sessionId, history, start, "auto", userId);
        }
        return generalReply(question, sessionId, history, start, false, null, userId);
    }

    private AssistantReply weatherReply(String question, String sessionId, List<ChatRecord> history,
                                        long start, Long userId) {
        int dayOffset = router.dayOffset(question);
        String city = router.extractCity(question);
        WeatherClient.WeatherResult wr = city == null ? null : weatherClient.weather(city, dayOffset);
        // 当前问题里没城市（如追问“那后天呢”），或猜出来的词查不到城市：从会话历史里找最近一次城市
        if (wr == null || (!wr.ok() && wr.text().contains("没有找到城市"))) {
            for (int i = history.size() - 1; i >= 0; i--) {
                String alt = router.extractCity(history.get(i).getQuestion());
                if (alt == null || alt.equals(city)) {
                    continue;
                }
                WeatherClient.WeatherResult altResult = weatherClient.weather(alt, dayOffset);
                if (wr == null || altResult.ok()) {
                    city = alt;
                    wr = altResult;
                    break;
                }
            }
        }
        if (city == null || wr == null) {
            String ask = "请告诉我要查询哪个城市的天气，例如：“东莞今天天气怎么样”。";
            saveRecord(sessionId, userId, question, ask);
            AssistantReply rep = base(ask, sessionId, "auto", false, elapsed(start));
            rep.setRoute("weather");
            rep.setRouteLabel("天气工具");
            rep.setNotice("自动模式 · 未识别到城市名：天气查询需要城市（Open-Meteo 免费接口，无需搜索 API）");
            return rep;
        }
        saveRecord(sessionId, userId, question, wr.text());
        AssistantReply rep = base(wr.text(), sessionId, "auto", false, elapsed(start));
        rep.setRoute("weather");
        rep.setRouteLabel("天气工具");
        rep.getSources().add(new AssistantReply.SourceItem(
                "Open-Meteo / wttr.in（免费天气接口）", "实时查询城市：" + city + (dayOffset > 0 ? "（预报第 +" + dayOffset + " 天）" : ""), null));
        rep.setNotice(wr.ok()
                ? "自动模式 · 天气类问题调用免费天气接口实时查询（数据来源：" + wr.source() + "），不是模型记忆；本地知识库未入库此内容"
                : "自动模式 · 天气接口暂时不可用，已如实说明，没有编造天气数据");
        return rep;
    }

    private AssistantReply webOrDegrade(String question, String sessionId, List<ChatRecord> history,
                                        long start, String mode, Long userId) {
        String prefix = "web".equals(mode) ? "联网模式" : "自动模式";
        if (!bailianClient.available()) {
            return generalReply(question, sessionId, history, start, true,
                    prefix + " · 未配置百炼 API Key，无法联网搜索，已降级为模型自身知识回答，涉及政策请以官方最新发布为准",
                    userId);
        }
        try {
            List<Map<String, String>> messages = buildMessages(WEB_SYSTEM, history, question);
            BailianClient.ChatResult result = bailianClient.webSearch(messages);
            String answer = result.content();
            if (blank(answer)) {
                throw new IllegalStateException("联网搜索返回为空");
            }
            saveRecord(sessionId, userId, question, answer);
            AssistantReply rep = base(answer, sessionId, mode, false, elapsed(start));
            rep.setRoute("web");
            rep.setRouteLabel("联网搜索");
            for (BailianClient.Link l : result.links()) {
                rep.getLinks().add(new AssistantReply.LinkItem(l.title(), l.url(), l.site()));
            }
            rep.setNotice("web".equals(mode)
                    ? "联网模式 · 强制由阿里云百炼联网搜索整理，来源链接见下方，可点开核对（模型：" + bailianClient.model() + "）"
                    : "自动模式 · 本地库未命中且属于时效/政策类问题，改由阿里云百炼联网搜索整理，来源链接见下方（模型：" + bailianClient.model() + "）");
            return rep;
        } catch (Exception e) {
            log.warn("[智能助手] 联网搜索失败，降级为模型直答：{}", e.getMessage());
            return generalReply(question, sessionId, history, start, true,
                    prefix + " · 联网搜索失败（" + shorten(e.getMessage()) + "），已降级为模型自身知识回答，涉及政策请以官方最新发布为准",
                    userId);
        }
    }

    private AssistantReply generalReply(String question, String sessionId, List<ChatRecord> history,
                                        long start, boolean degraded, String notice, Long userId) {
        if (!bailianClient.available()) {
            throw new IllegalStateException("未配置百炼 API Key（app.assistant.api-key），智能助手无法调用大模型");
        }
        BailianClient.ChatResult result = bailianClient.chat(buildMessages(GENERAL_SYSTEM, history, question));
        String answer = result.content();
        if (blank(answer)) {
            throw new IllegalStateException("模型未返回内容");
        }
        saveRecord(sessionId, userId, question, answer);
        AssistantReply rep = base(answer, sessionId, "auto", false, elapsed(start));
        rep.setRoute("model");
        rep.setRouteLabel("模型通用知识");
        rep.setDegraded(degraded);
        rep.setNotice(notice != null ? notice
                : "由大模型（" + bailianClient.model() + "）通用知识直接回答，未引用本地政策库；如涉及具体政策、补贴、办理条件，请以官方发布或入库文件为准");
        return rep;
    }

    // ------------------------------------------------------------------ 辅助

    private List<Map<String, Object>> retrieveWithScores(String question) {
        try {
            qdrantClient.ensureCollection();
            List<Float> vector = siliconFlowClient.embed(question);
            if (vector == null || vector.isEmpty()) {
                return List.of();
            }
            return qdrantClient.searchWithScores(vector, 3);
        } catch (Exception e) {
            log.warn("[智能助手] 本地检索失败，将交由路由兜底：{}", e.getMessage());
            return List.of();
        }
    }

    private List<AssistantReply.SourceItem> toSources(List<Map<String, Object>> hits) {
        List<AssistantReply.SourceItem> list = new ArrayList<>();
        for (Map<String, Object> hit : hits) {
            if (list.size() >= 2) {
                break;
            }
            String content = String.valueOf(hit.getOrDefault("content", ""));
            String doc = String.valueOf(hit.getOrDefault("docName", "政策文本片段"));
            Double score = hit.get("score") instanceof Number n
                    ? Math.round(n.doubleValue() * 1000) / 1000.0 : null;
            String snippet = content.length() > 80 ? content.substring(0, 80) + "…" : content;
            list.add(new AssistantReply.SourceItem(doc, snippet, score));
        }
        return list;
    }

    private List<Map<String, String>> buildMessages(String system, List<ChatRecord> history, String question) {
        List<Map<String, String>> messages = new ArrayList<>();
        if (system != null) {
            messages.add(msg("system", system));
        }
        for (ChatRecord r : history) {
            if (!blank(r.getQuestion())) {
                messages.add(msg("user", shorten(r.getQuestion())));
            }
            if (!blank(r.getAnswer())) {
                messages.add(msg("assistant", clip(r.getAnswer(), 500)));
            }
        }
        messages.add(msg("user", question));
        return messages;
    }

    private Map<String, String> msg(String role, String content) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content == null ? "" : content);
        return m;
    }

    private List<ChatRecord> loadHistory(String sessionId, Long userId) {
        int limit = Math.max(0, props.getHistoryTurns()) * 2;
        if (limit <= 0) {
            return List.of();
        }
        try {
            List<ChatRecord> list = chatRecordMapper.listBySession(userId, sessionId, limit);
            List<ChatRecord> chrono = new ArrayList<>(list);
            Collections.reverse(chrono);
            return chrono;
        } catch (Exception e) {
            log.warn("[智能助手] 读取会话历史失败（不影响本次回答）：{}", e.getMessage());
            return List.of();
        }
    }

    private void saveRecord(String sessionId, Long userId, String question, String answer) {
        try {
            ChatRecord record = new ChatRecord();
            record.setUserId(userId);
            record.setQuestion(question);
            record.setAnswer(answer);
            record.setSessionId(sessionId);
            chatRecordMapper.insert(record);
        } catch (Exception e) {
            log.warn("[智能助手] 写入问答记录失败（不影响回答）：{}", e.getMessage());
        }
    }

    private AssistantReply base(String answer, String sessionId, String mode, boolean cacheHit, long costMs) {
        AssistantReply rep = new AssistantReply();
        rep.setAnswer(answer == null || answer.isBlank() ? "（模型未返回内容）" : answer);
        rep.setSessionId(sessionId);
        rep.setMode(mode);
        rep.setCacheHit(cacheHit);
        rep.setCostMs(costMs);
        return rep;
    }

    /** 会话 ID：缺省为 default；只允许 1-64 位字母/数字/下划线/连字符（前端生成形如 s...，历史演示 ID 形如 s-demo-01） */
    private static String normalizeSessionId(String raw) {
        String sid = blank(raw) ? "default" : raw.trim();
        if (sid.length() > 64 || !sid.matches("^[A-Za-z0-9_-]+$")) {
            throw new IllegalArgumentException("sessionId 格式不正确（1-64 位字母、数字、下划线或连字符）");
        }
        return sid;
    }

    private static String normalizeMode(String raw) {
        if (raw == null) {
            return "auto";
        }
        String m = raw.trim().toLowerCase();
        return switch (m) {
            case "local", "web" -> m;
            default -> "auto";
        };
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static long elapsed(long start) {
        return System.currentTimeMillis() - start;
    }

    private static double number(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static String shorten(String s) {
        if (s == null) {
            return "";
        }
        String oneLine = s.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 60 ? oneLine.substring(0, 60) + "…" : oneLine;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
