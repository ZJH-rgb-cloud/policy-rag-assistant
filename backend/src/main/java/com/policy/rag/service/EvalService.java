package com.policy.rag.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.policy.rag.dto.EvalDataset;
import com.policy.rag.dto.EvalRecord;
import com.policy.rag.dto.RagSearchResult;
import com.policy.rag.util.OllamaClient;
import com.policy.rag.util.QdrantBClient;
import com.policy.rag.util.QdrantClient;
import com.policy.rag.util.SiliconFlowClient;
import com.policy.rag.util.TextSplitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RAG A/B 双链路评测服务（2026-12-26 评测重建，替代原「6 题 + 人工打分」试点口径）。
 *
 * 评测口径（可从评测集 + 结果 JSON 完整复算）：
 *  - 语料：classpath:eval/eval-dataset.json 中 8 篇独立评测文档，A/B 两条链路灌入同一份语料（每篇 1 块）
 *  - 题目：40 题 = 32 道可答 + 8 道库外应拒答
 *  - Recall@3 ：可答题的期望文档 key 是否出现在 top3 召回结果中（多期望文档按命中比例）
 *  - 答案正确 ：可答题未被拒答，且 requiredFacts 全部关键要点组命中；应拒答题按是否拒答判定
 *  - 拒答率   ：应拒答题中模型明确拒答的比例；另有可答题误拒率
 *  - 延迟     ：仅统计成功样本；P50 / P95 用最近秩法（nearest-rank）
 *  - 缓存     ：评测前清空 Redis（冷跑），答完写缓存；全部跑完后再用同题做一次热缓存读回验证
 *               （冷缓存命中率应≈0%，热缓存命中率反映读写/线路隔离是否生效，不代表线上自然命中率）
 *
 * 线路 A = SiliconFlowClient + QdrantClient（policy_docs, 1024 维）
 * 线路 B = OllamaClient     + QdrantBClient（policy_doc_b, 768 维）
 */
@Service
public class EvalService {

    private static final Logger log = LoggerFactory.getLogger(EvalService.class);

    /** 召回条数，与线上 top3 检索一致 */
    private static final int TOP_K = 3;
    /** 评测文档切片大小：保证每篇评测文档切为 1 块，Recal@3 与线上行为一致 */
    private static final int CHUNK_SIZE = 300;
    private static final String DATASET_RESOURCE = "eval/eval-dataset.json";

    /** 评估导出的 CSV 文件名（写在项目根目录） */
    public static final String CSV_FILE = "rag_eval_result.csv";
    /** 最近一次评估结果文件名（前端可视化只读读取） */
    public static final String RESULT_FILE = "rag_eval_last.json";
    /** 结果格式版本：2 = 40 题新口径；1 = 旧 6 题人工打分口径 */
    public static final int FORMAT_VERSION = 2;

    private final SiliconFlowClient siliconFlowClient;
    private final QdrantClient qdrantClient;
    private final OllamaClient ollamaClient;
    private final QdrantBClient qdrantBClient;
    private final TextSplitter textSplitter;
    private final CacheService cacheService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile EvalDataset cachedDataset;

    public EvalService(SiliconFlowClient siliconFlowClient, QdrantClient qdrantClient,
                       OllamaClient ollamaClient, QdrantBClient qdrantBClient,
                       TextSplitter textSplitter, CacheService cacheService) {
        this.siliconFlowClient = siliconFlowClient;
        this.qdrantClient = qdrantClient;
        this.ollamaClient = ollamaClient;
        this.qdrantBClient = qdrantBClient;
        this.textSplitter = textSplitter;
        this.cacheService = cacheService;
    }

    /** 读取并校验评测集（首次调用后缓存；评测集写错会直接抛错，不会静默跳过） */
    public EvalDataset dataset() {
        EvalDataset d = cachedDataset;
        if (d != null) {
            return d;
        }
        synchronized (this) {
            d = cachedDataset;
            if (d == null) {
                try (InputStream in = new ClassPathResource(DATASET_RESOURCE).getInputStream()) {
                    d = objectMapper.readValue(in, EvalDataset.class);
                    d.validate();
                } catch (Exception e) {
                    throw new IllegalStateException("评测集加载失败: " + e.getMessage(), e);
                }
                cachedDataset = d;
                log.info("[eval] 评测集已加载: {}（{} 题，可答 {} / 应拒答 {}，文档 {} 篇）",
                        d.getId(), d.getQuestions().size(), d.answerableCount(), d.unanswerableCount(),
                        d.getDocuments().size());
            }
        }
        return d;
    }

    /** 评测集元信息（给 /eval/init、/eval/run 与前端展示用；只带文档 key/名称，不带正文） */
    public Map<String, Object> datasetInfo() {
        EvalDataset ds = dataset();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ds.getId());
        m.put("name", ds.getName());
        m.put("version", ds.getVersion());
        m.put("documentCount", ds.getDocuments().size());
        m.put("questionCount", ds.getQuestions().size());
        m.put("answerableCount", ds.answerableCount());
        m.put("unanswerableCount", ds.unanswerableCount());
        List<Map<String, Object>> docs = new ArrayList<>();
        for (EvalDataset.Document d : ds.getDocuments()) {
            Map<String, Object> dm = new LinkedHashMap<>();
            dm.put("key", d.getKey());
            dm.put("name", d.getName());
            docs.add(dm);
        }
        m.put("documents", docs);
        return m;
    }

    /**
     * 初始化：清空 A/B 两库与缓存，并灌入同一份评测语料（8 篇文档），保证对比公平。
     */
    public Map<String, Object> initTestData() {
        beginRun();
        try {
            EvalDataset ds = dataset();
            log.info("[eval] 重置评测向量库并灌入 {} 篇评测文档（{}）...", ds.getDocuments().size(), ds.getId());
            qdrantClient.ensureCollection();
            qdrantBClient.ensureCollection();
            qdrantClient.clearCollection();
            qdrantBClient.clearCollection();
            cacheService.clear();

            // 先切片，再一次性批量向量化（A/B 各 1 次批量请求），减少外部调用次数
            List<PendingChunk> pending = new ArrayList<>();
            for (EvalDataset.Document doc : ds.getDocuments()) {
                List<String> chunks = textSplitter.splitBySize(doc.getContent(), CHUNK_SIZE);
                if (chunks.isEmpty()) {
                    throw new IllegalStateException("评测文档内容为空: " + doc.getKey());
                }
                for (int i = 0; i < chunks.size(); i++) {
                    pending.add(new PendingChunk(doc, i, chunks.get(i)));
                }
            }
            List<String> texts = new ArrayList<>();
            for (PendingChunk p : pending) {
                texts.add(p.text());
            }
            List<List<Float>> aVectors = siliconFlowClient.embedBatch(texts);
            List<List<Float>> bVectors = ollamaClient.embedBatch(texts);
            if (aVectors.size() != pending.size() || bVectors.size() != pending.size()) {
                throw new IllegalStateException("向量数量与评测文档分块数量不一致: chunks=" + pending.size()
                        + ", A=" + aVectors.size() + ", B=" + bVectors.size());
            }

            long idBase = System.currentTimeMillis() * 1000L;
            for (int i = 0; i < pending.size(); i++) {
                PendingChunk p = pending.get(i);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("docId", 900000 + i);
                payload.put("docName", p.doc().getName());
                payload.put("docKey", p.doc().getKey());
                payload.put("chunkIndex", p.chunkIndex());
                payload.put("content", p.text());
                payload.put("text", p.text());
                long pointId = idBase + i;
                qdrantClient.upsertPoint(pointId, aVectors.get(i), payload);
                qdrantBClient.upsertPoint(pointId, bVectors.get(i), payload);
            }

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("dataset", datasetInfo());
            res.put("aDocs", ds.getDocuments().size());
            res.put("bDocs", ds.getDocuments().size());
            res.put("aChunks", pending.size());
            res.put("bChunks", pending.size());
            res.put("aPoints", qdrantClient.countPoints());
            res.put("bPoints", qdrantBClient.countPoints());
            res.put("message", "A/B 两库已重置并灌入 " + ds.getDocuments().size()
                    + " 篇评测文档（同一份语料，共 " + pending.size() + " 块），旧问答缓存已清空");
            log.info("[eval] 初始化完成: docs={} chunks={} A点={} B点={}",
                    ds.getDocuments().size(), pending.size(), res.get("aPoints"), res.get("bPoints"));
            return res;
        } finally {
            endRun();
        }
    }

    /**
     * 单独检索（只读，不生成答案、不写缓存）：用于排查召回片段与相似度分数。
     */
    public RagSearchResult searchOnly(String question, boolean useB) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        Retrieval ret = retrieve(question.trim(), useB);
        RagSearchResult res = new RagSearchResult();
        res.setQuestion(question);
        res.setSearchCostMs(ret.searchMs());
        res.setChunks(ret.chunks());
        res.setScores(ret.scores());
        return res;
    }

    /**
     * 批量评估：40 题 × A/B 两线，冷启动采集检索/生成指标，再热缓存复测，最后清理缓存。
     * 单题单线失败只影响该条记录（aError / bError），不会中断整批。
     */
    public List<EvalRecord> runBatchEval() {
        beginRun();
        try {
            EvalDataset ds = dataset();
            List<EvalDataset.Question> questions = ds.getQuestions();
            long runStart = System.currentTimeMillis();
            log.info("[eval] 开始批量评测: {} 题 × A/B 两线（先清空 Redis 缓存，冷启动）", questions.size());
            cacheService.clear();

            List<EvalRecord> records = new ArrayList<>();
            for (EvalDataset.Question q : questions) {
                EvalRecord r = new EvalRecord();
                r.setId(q.getId());
                r.setCategory(q.getCategory());
                r.setAnswerable(q.isAnswerable());
                r.setQuestion(q.getQuestion());
                r.setExpectedDocs(q.getExpectedDocs());
                r.setReferenceAnswer(q.getReferenceAnswer());

                LineOutcome a = evaluateLine(q, false);
                applyOutcome(r, a, false);
                LineOutcome b = evaluateLine(q, true);
                applyOutcome(r, b, true);

                records.add(r);
                log.info("[eval] {} [{}] A: recall={} cov={} refused={} correct={} err={} {}ms | "
                                + "B: recall={} cov={} refused={} correct={} err={} {}ms",
                        q.getId(), q.getCategory(), r.getARecallAt3(), r.getAFactCoverage(), r.getARefused(),
                        r.getACorrect(), r.getAError() != null, r.getATotalMs(), r.getBRecallAt3(),
                        r.getBFactCoverage(), r.getBRefused(), r.getBCorrect(), r.getBError() != null, r.getBTotalMs());
            }

            // 热缓存复测：同题再次读 Redis，验证写入、命中与线路隔离（不影响上面的成绩与延迟）
            for (int i = 0; i < records.size(); i++) {
                warmCacheProbe(questions.get(i), records.get(i), false);
                warmCacheProbe(questions.get(i), records.get(i), true);
            }
            cacheService.clear(); // 评测答案不留在线上缓存，避免与业务问答串答案
            log.info("[eval] 批量评测完成: {} 题，耗时 {}s，评测缓存已清理", records.size(),
                    Math.round((System.currentTimeMillis() - runStart) / 1000.0));
            return records;
        } finally {
            endRun();
        }
    }

    // ------------------------------------------------------------------ 单题单线

    private LineOutcome evaluateLine(EvalDataset.Question q, boolean useB) {
        LineOutcome o = new LineOutcome();
        String route = useB ? "B" : "A";

        // 冷启动缓存探测：评测前已 clear，正常应为未命中；若命中说明清缓存失败/有并发写入
        o.coldCacheHit = cacheService.get(route, q.getQuestion()) != null;

        Retrieval ret;
        try {
            ret = retrieve(q.getQuestion(), useB);
        } catch (Exception e) {
            o.error = shorten(e.getMessage());
            o.answer = "ERROR: " + o.error;
            return o;
        }
        o.searchMs = ret.searchMs();
        List<String> displayDocs = new ArrayList<>();
        for (String key : ret.docKeys()) {
            if (key != null && !key.isBlank() && !displayDocs.contains(key)) {
                displayDocs.add(key);
            }
        }
        o.retrievedDocs = displayDocs;
        if (q.isAnswerable()) {
            Double recall = EvalScorer.recallAt3(ret.docKeys(), q.getExpectedDocs());
            o.recallAt3 = recall == null ? null : EvalScorer.round4(recall);
        }

        String context = String.join("\n\n", ret.chunks());
        long g0 = System.currentTimeMillis();
        String answer;
        try {
            answer = useB ? ollamaClient.chat(q.getQuestion(), context)
                    : siliconFlowClient.chat(q.getQuestion(), context);
        } catch (Exception e) {
            o.genMs = Math.max(0, System.currentTimeMillis() - g0);
            o.totalMs = o.searchMs + o.genMs;
            o.error = shorten(e.getMessage());
            o.answer = "ERROR: " + o.error;
            return o;
        }
        o.genMs = Math.max(0, System.currentTimeMillis() - g0);
        o.totalMs = o.searchMs + o.genMs;
        o.answer = answer == null ? "" : answer.trim();
        o.refused = EvalScorer.isRefused(o.answer);
        if (q.isAnswerable()) {
            double coverage = EvalScorer.factCoverage(o.answer, q.getRequiredFacts());
            o.factCoverage = EvalScorer.round4(coverage);
            o.correct = !o.refused && coverage >= 1.0;
        } else {
            o.correct = o.refused; // 应拒答题：明确拒答才算正确，硬答/编造算错
        }
        // 写入生产缓存（key 与线上一致），供随后热缓存复测
        cacheService.put(route, q.getQuestion(), o.answer);
        return o;
    }

    private Retrieval retrieve(String question, boolean useB) {
        long start = System.currentTimeMillis();
        List<Float> qVector = useB ? ollamaClient.embed(question) : siliconFlowClient.embed(question);
        List<Map<String, Object>> hits = useB ? qdrantBClient.searchWithScores(qVector, TOP_K)
                : qdrantClient.searchWithScores(qVector, TOP_K);
        List<String> chunks = new ArrayList<>();
        List<String> docKeys = new ArrayList<>();
        List<Double> scores = new ArrayList<>();
        for (Map<String, Object> hit : hits) {
            chunks.add(String.valueOf(hit.getOrDefault("content", "")));
            Object key = hit.get("docKey");
            docKeys.add(key == null ? "" : key.toString());
            Object score = hit.get("score");
            scores.add(score instanceof Number n ? n.doubleValue() : 0.0);
        }
        return new Retrieval(Math.max(0, System.currentTimeMillis() - start), chunks, docKeys, scores);
    }

    private void warmCacheProbe(EvalDataset.Question q, EvalRecord r, boolean useB) {
        String route = useB ? "B" : "A";
        long t0 = System.nanoTime();
        String cached = cacheService.get(route, q.getQuestion());
        long ms = Math.max(0, (System.nanoTime() - t0) / 1_000_000L);
        String answer = useB ? r.getBAnswer() : r.getAAnswer();
        boolean hit = cached != null && answer != null && !answer.startsWith("ERROR:") && cached.equals(answer);
        if (useB) {
            r.setBWarmCacheHit(hit);
            r.setBWarmCacheMs(hit ? ms : null);
        } else {
            r.setAWarmCacheHit(hit);
            r.setAWarmCacheMs(hit ? ms : null);
        }
    }

    private void applyOutcome(EvalRecord r, LineOutcome o, boolean useB) {
        if (useB) {
            r.setBRetrievedDocs(o.retrievedDocs);
            r.setBRecallAt3(o.recallAt3);
            r.setBRefused(o.refused);
            r.setBFactCoverage(o.factCoverage);
            r.setBCorrect(o.correct);
            r.setBSearchMs(o.searchMs);
            r.setBGenMs(o.genMs);
            r.setBTotalMs(o.totalMs);
            r.setBAnswer(o.answer);
            r.setBError(o.error);
            r.setBColdCacheHit(o.coldCacheHit);
        } else {
            r.setARetrievedDocs(o.retrievedDocs);
            r.setARecallAt3(o.recallAt3);
            r.setARefused(o.refused);
            r.setAFactCoverage(o.factCoverage);
            r.setACorrect(o.correct);
            r.setASearchMs(o.searchMs);
            r.setAGenMs(o.genMs);
            r.setATotalMs(o.totalMs);
            r.setAAnswer(o.answer);
            r.setAError(o.error);
            r.setAColdCacheHit(o.coldCacheHit);
        }
    }

    // ------------------------------------------------------------------ 汇总指标

    /**
     * 按记录汇总指标（不触发任何模型调用，/eval/run 保存与 /eval/summary 共用）。
     * 比率类指标保留 4 位小数；延迟只统计无错误的成功样本。
     */
    public Map<String, Object> summary(List<EvalRecord> list) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (list == null || list.isEmpty()) {
            return out;
        }
        int n = list.size();
        int answerable = 0;
        for (EvalRecord r : list) {
            if (Boolean.TRUE.equals(r.getAnswerable())) answerable++;
        }
        Map<String, Object> a = lineSummary(list, false);
        Map<String, Object> b = lineSummary(list, true);
        out.put("questionCount", n);
        out.put("answerableCount", answerable);
        out.put("unanswerableCount", n - answerable);
        out.put("lineA", a);
        out.put("lineB", b);
        out.put("comparison", comparison(a, b));
        return out;
    }

    private Map<String, Object> lineSummary(List<EvalRecord> list, boolean useB) {
        int ansCount = 0, unansCount = 0;
        int correctAns = 0, refusedUnans = 0, falseRefusal = 0;
        int errorCount = 0, coldHits = 0, warmHits = 0;
        double recallSum = 0, coverageSum = 0;
        List<Long> totals = new ArrayList<>(), searches = new ArrayList<>(), gens = new ArrayList<>(), warmMs = new ArrayList<>();

        for (EvalRecord r : list) {
            boolean answerable = Boolean.TRUE.equals(r.getAnswerable());
            boolean error = errorOf(r, useB) != null;
            boolean refused = refusedOf(r, useB);
            boolean correct = correctOf(r, useB);
            if (coldHitOf(r, useB)) coldHits++;
            if (warmHitOf(r, useB)) {
                warmHits++;
                Long wm = warmMsOf(r, useB);
                if (wm != null) warmMs.add(wm);
            }
            if (error) {
                errorCount++;
            } else {
                totals.add(totalMsOf(r, useB));
                searches.add(searchMsOf(r, useB));
                gens.add(genMsOf(r, useB));
            }
            if (answerable) {
                ansCount++;
                if (correct) correctAns++;
                if (refused) falseRefusal++;
                Double recall = recallOf(r, useB);
                recallSum += recall == null ? 0.0 : recall;
                Double coverage = coverageOf(r, useB);
                coverageSum += coverage == null ? 0.0 : coverage;
            } else {
                unansCount++;
                if (correct) refusedUnans++;
            }
        }

        Map<String, Object> s = new LinkedHashMap<>();
        s.put("recallAt3", avgRate(recallSum, ansCount));
        s.put("answerAccuracy", rate(correctAns, ansCount));
        s.put("factCoverage", avgRate(coverageSum, ansCount));
        s.put("refusalRate", rate(refusedUnans, unansCount));
        s.put("falseRefusalRate", rate(falseRefusal, ansCount));
        s.put("overallAccuracy", rate(correctAns + refusedUnans, list.size()));
        s.put("errorCount", errorCount);
        s.put("successCount", totals.size());
        s.put("avgSearchMs", avgLong(searches));
        s.put("avgGenMs", avgLong(gens));
        s.put("avgTotalMs", avgLong(totals));
        s.put("p50SearchMs", EvalScorer.percentile(searches, 0.50));
        s.put("p95SearchMs", EvalScorer.percentile(searches, 0.95));
        s.put("p50GenMs", EvalScorer.percentile(gens, 0.50));
        s.put("p95GenMs", EvalScorer.percentile(gens, 0.95));
        s.put("p50TotalMs", EvalScorer.percentile(totals, 0.50));
        s.put("p95TotalMs", EvalScorer.percentile(totals, 0.95));
        s.put("coldCacheHitRate", rate(coldHits, list.size()));
        s.put("warmCacheHitRate", rate(warmHits, list.size()));
        s.put("warmAvgCacheMs", avgLong(warmMs));
        return s;
    }

    private Map<String, Object> comparison(Map<String, Object> a, Map<String, Object> b) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("note", "差值为 B - A；耗时比值为 B ÷ A（基于成功样本的平均总耗时）");
        Double aAvg = asDouble(a.get("avgTotalMs"));
        Double bAvg = asDouble(b.get("avgTotalMs"));
        c.put("latencyRatioBOverA", (aAvg != null && bAvg != null && aAvg > 0)
                ? EvalScorer.round4(bAvg / aAvg) : null);
        c.put("recallDelta", delta(a.get("recallAt3"), b.get("recallAt3")));
        c.put("accuracyDelta", delta(a.get("answerAccuracy"), b.get("answerAccuracy")));
        c.put("refusalDelta", delta(a.get("refusalRate"), b.get("refusalRate")));
        c.put("p95DeltaMs", deltaLong(a.get("p95TotalMs"), b.get("p95TotalMs")));
        return c;
    }

    // ------------------------------------------------------------------ 导出与读取

    /**
     * 导出 CSV（带 UTF-8 BOM，Excel 直接打开不乱码）。
     * aScore / bScore 留空供人工抽检填 0~5 分；自动判定结果在 aCorrect / bCorrect 等列。
     */
    public String exportCsv(List<EvalRecord> list) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("id,category,answerable,question,expectedDocs,referenceAnswer,")
                .append("aRetrievedDocs,aRecallAt3,aRefused,aFactCoverage,aCorrect,aSearchMs,aGenMs,aTotalMs,")
                .append("aAnswer,aError,aColdCacheHit,aWarmCacheHit,")
                .append("bRetrievedDocs,bRecallAt3,bRefused,bFactCoverage,bCorrect,bSearchMs,bGenMs,bTotalMs,")
                .append("bAnswer,bError,bColdCacheHit,bWarmCacheHit,")
                .append("aScore,bScore\n");
        for (EvalRecord rec : list) {
            sb.append(csv(rec.getId())).append(',')
                    .append(csv(rec.getCategory())).append(',')
                    .append(csvBool(rec.getAnswerable())).append(',')
                    .append(csv(rec.getQuestion())).append(',')
                    .append(csv(join(rec.getExpectedDocs()))).append(',')
                    .append(csv(rec.getReferenceAnswer())).append(',')
                    // A 线
                    .append(csv(join(rec.getARetrievedDocs()))).append(',')
                    .append(csvNum(rec.getARecallAt3())).append(',')
                    .append(csvBool(rec.getARefused())).append(',')
                    .append(csvNum(rec.getAFactCoverage())).append(',')
                    .append(csvBool(rec.getACorrect())).append(',')
                    .append(rec.getASearchMs()).append(',')
                    .append(rec.getAGenMs()).append(',')
                    .append(rec.getATotalMs()).append(',')
                    .append(csv(rec.getAAnswer())).append(',')
                    .append(csv(rec.getAError())).append(',')
                    .append(csvBool(rec.getAColdCacheHit())).append(',')
                    .append(csvBool(rec.getAWarmCacheHit())).append(',')
                    // B 线
                    .append(csv(join(rec.getBRetrievedDocs()))).append(',')
                    .append(csvNum(rec.getBRecallAt3())).append(',')
                    .append(csvBool(rec.getBRefused())).append(',')
                    .append(csvNum(rec.getBFactCoverage())).append(',')
                    .append(csvBool(rec.getBCorrect())).append(',')
                    .append(rec.getBSearchMs()).append(',')
                    .append(rec.getBGenMs()).append(',')
                    .append(rec.getBTotalMs()).append(',')
                    .append(csv(rec.getBAnswer())).append(',')
                    .append(csv(rec.getBError())).append(',')
                    .append(csvBool(rec.getBColdCacheHit())).append(',')
                    .append(csvBool(rec.getBWarmCacheHit())).append(',')
                    // 人工抽检分（留空）
                    .append(csvNum(rec.getAScore() == null ? null : rec.getAScore().doubleValue())).append(',')
                    .append(csvNum(rec.getBScore() == null ? null : rec.getBScore().doubleValue())).append('\n');
        }
        try (Writer w = new OutputStreamWriter(new FileOutputStream(CSV_FILE), StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write(sb.toString());
        }
        log.info("[eval] CSV 已导出: {}", CSV_FILE);
        return CSV_FILE;
    }

    /** 保存最近一次评估结果（/eval/run 成功后调用），供前端「评测可视化」只读读取 */
    public void saveLastResult(Map<String, Object> data) {
        try {
            Map<String, Object> wrap = new LinkedHashMap<>(data);
            wrap.put("formatVersion", FORMAT_VERSION);
            wrap.put("savedAt", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(new File(RESULT_FILE), wrap);
            log.info("[eval] 最近一次评估结果已保存: {}", RESULT_FILE);
        } catch (Exception e) {
            log.warn("[eval] 保存评估结果失败: {}", e.getMessage());
        }
    }

    /**
     * 读取最近一次评估结果；文件不存在或损坏返回 null。
     * 旧格式（没有 formatVersion 或版本 < 2）会附带 legacy=true，前端据此提示重跑，不冒充新口径。
     */
    public Map<String, Object> loadLastResult() {
        File f = new File(RESULT_FILE);
        if (!f.exists()) {
            return null;
        }
        try {
            Map<String, Object> m = objectMapper.readValue(f, new TypeReference<Map<String, Object>>() {});
            Object fv = m.get("formatVersion");
            if (!(fv instanceof Number num) || num.intValue() < FORMAT_VERSION) {
                m.putIfAbsent("formatVersion", 1);
                m.put("legacy", true);
            } else {
                // 新口径结果：dataset 元信息始终以当前评测集为准（补齐历史结果里缺少的 documents 名称映射）
                try {
                    m.put("dataset", datasetInfo());
                } catch (Exception ignored) {
                    // 评测集读取失败时仍返回原结果，详情由 /eval/run 报错
                }
            }
            m.put("source", RESULT_FILE);
            return m;
        } catch (Exception e) {
            log.warn("[eval] 读取评估结果失败: {}", e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------ 小工具

    private void beginRun() {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("已有评测任务正在执行（初始化/批量评估），请等待完成后再试");
        }
    }

    private void endRun() {
        running.set(false);
    }

    private static String shorten(String s) {
        if (s == null || s.isBlank()) return "未知错误";
        String oneLine = s.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 200 ? oneLine : oneLine.substring(0, 200) + "...";
    }

    /** CSV 文本单元格：双引号翻倍并整体加引号；null 输出空串 */
    private static String csv(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static String csvNum(Double v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static String csvBool(Boolean b) {
        return b == null ? "" : String.valueOf(b);
    }

    private static String join(List<String> list) {
        return list == null ? "" : String.join("|", list);
    }

    private static Double rate(int numerator, int denominator) {
        if (denominator <= 0) return null;
        return EvalScorer.round4((double) numerator / denominator);
    }

    private static Double avgRate(double sum, int denominator) {
        if (denominator <= 0) return null;
        return EvalScorer.round4(sum / denominator);
    }

    private static Long avgLong(List<Long> values) {
        if (values == null || values.isEmpty()) return null;
        long sum = 0;
        for (Long v : values) sum += v;
        return Math.round((double) sum / values.size());
    }

    private static Double asDouble(Object o) {
        return o instanceof Number n ? n.doubleValue() : null;
    }

    private static Double delta(Object a, Object b) {
        Double da = asDouble(a), db = asDouble(b);
        if (da == null || db == null) return null;
        return EvalScorer.round4(db - da);
    }

    private static Long deltaLong(Object a, Object b) {
        Double da = asDouble(a), db = asDouble(b);
        if (da == null || db == null) return null;
        return Math.round(db - da);
    }

    // 统一按 A/B 线读取字段，避免汇总代码里到处写三目分支
    private static Double recallOf(EvalRecord r, boolean useB) {
        return useB ? r.getBRecallAt3() : r.getARecallAt3();
    }

    private static boolean refusedOf(EvalRecord r, boolean useB) {
        return Boolean.TRUE.equals(useB ? r.getBRefused() : r.getARefused());
    }

    private static Double coverageOf(EvalRecord r, boolean useB) {
        return useB ? r.getBFactCoverage() : r.getAFactCoverage();
    }

    private static boolean correctOf(EvalRecord r, boolean useB) {
        return Boolean.TRUE.equals(useB ? r.getBCorrect() : r.getACorrect());
    }

    private static long searchMsOf(EvalRecord r, boolean useB) {
        return useB ? r.getBSearchMs() : r.getASearchMs();
    }

    private static long genMsOf(EvalRecord r, boolean useB) {
        return useB ? r.getBGenMs() : r.getAGenMs();
    }

    private static long totalMsOf(EvalRecord r, boolean useB) {
        return useB ? r.getBTotalMs() : r.getATotalMs();
    }

    private static String errorOf(EvalRecord r, boolean useB) {
        return useB ? r.getBError() : r.getAError();
    }

    private static boolean coldHitOf(EvalRecord r, boolean useB) {
        return Boolean.TRUE.equals(useB ? r.getBColdCacheHit() : r.getAColdCacheHit());
    }

    private static boolean warmHitOf(EvalRecord r, boolean useB) {
        return Boolean.TRUE.equals(useB ? r.getBWarmCacheHit() : r.getAWarmCacheHit());
    }

    private static Long warmMsOf(EvalRecord r, boolean useB) {
        return useB ? r.getBWarmCacheMs() : r.getAWarmCacheMs();
    }

    // ------------------------------------------------------------------ 内部结构

    private record PendingChunk(EvalDataset.Document doc, int chunkIndex, String text) {
    }

    private record Retrieval(long searchMs, List<String> chunks, List<String> docKeys, List<Double> scores) {
    }

    private static final class LineOutcome {
        String answer = "";
        String error;
        List<String> retrievedDocs = Collections.emptyList();
        Double recallAt3;
        boolean refused;
        Double factCoverage;
        boolean correct;
        long searchMs;
        long genMs;
        long totalMs;
        boolean coldCacheHit;
    }
}
