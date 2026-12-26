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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * RAG A/B 双链路评测服务（2026-12-26 评测重建 v2：40 题规则判分 + 多轮重复 + 按 runId 归档）。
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
 *  - 多轮     ：rounds 轮独立重复（每轮先清缓存、各自冷跑 + 热缓存复测）；summary 为各轮均值，
 *               aggregate 给出均值/总体标准差/最小/最大与各轮明细，stability 统计每题在 N 轮中的判定次数
 *  - 归档     ：每次 /eval/run 写入 eval_history/<runId>.json（完整多轮明细）与 <runId>.csv（逐轮逐题），
 *               同时覆盖 rag_eval_last.json（最近一次）与 rag_eval_result.csv（最后一轮明细）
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

    /** 评估导出的 CSV 文件名（写在项目根目录：最后一轮逐题明细，32 列口径不变） */
    public static final String CSV_FILE = "rag_eval_result.csv";
    /** 最近一次评估结果文件名（前端可视化只读读取） */
    public static final String RESULT_FILE = "rag_eval_last.json";
    /** 评估归档目录：每次跑批一个 run-*.json（完整）与 run-*.csv（逐轮逐题，首列 round） */
    public static final String HISTORY_DIR = "eval_history";
    /** 结果格式版本：3 = 多轮重复评测 + runId 归档；2 = 单轮 40 题规则判分；1 = 旧 6 题人工打分 */
    public static final int FORMAT_VERSION = 3;
    /** 低于此版本视为旧 6 题口径（legacy），>=2 均按 40 题新口径展示 */
    public static final int MIN_SUPPORTED_VERSION = 2;
    /** 单次跑批允许的重复轮数范围；默认 3 轮（可在 /eval/run?rounds= 指定 1~5） */
    public static final int MIN_ROUNDS = 1;
    public static final int MAX_ROUNDS = 5;
    public static final int DEFAULT_ROUNDS = 3;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter RUN_ID_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Pattern RUN_ID_PATTERN = Pattern.compile("run-\\d{8}-\\d{6}(-\\d+)?");
    private static final String CSV_HEADER = "id,category,answerable,question,expectedDocs,referenceAnswer,"
            + "aRetrievedDocs,aRecallAt3,aRefused,aFactCoverage,aCorrect,aSearchMs,aGenMs,aTotalMs,"
            + "aAnswer,aError,aColdCacheHit,aWarmCacheHit,"
            + "bRetrievedDocs,bRecallAt3,bRefused,bFactCoverage,bCorrect,bSearchMs,bGenMs,bTotalMs,"
            + "bAnswer,bError,bColdCacheHit,bWarmCacheHit,"
            + "aScore,bScore";

    private final SiliconFlowClient siliconFlowClient;
    private final QdrantClient qdrantClient;
    private final OllamaClient ollamaClient;
    private final QdrantBClient qdrantBClient;
    private final TextSplitter textSplitter;
    private final CacheService cacheService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile EvalDataset cachedDataset;

    // 评测进度（仅内存，供 /eval/progress 轮询；不落盘、不参与结果）
    private final Object progressLock = new Object();
    private String pPhase = "idle";
    private String pRunId = "";
    private int pRound;
    private int pTotalRounds;
    private int pDoneQuestions;
    private int pTotalQuestions;
    private long pStartedAt;
    private long pFinishedAt;
    private String pMessage = "";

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
        long startedAt = System.currentTimeMillis();
        setProgress("init", "", 0, 0, 0, 0, startedAt, "重置评测语料：清空 A/B 两库与缓存，灌入评测文档");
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
            setProgress("idle", "", 0, 0, 0, 0, startedAt, "评测语料初始化完成");
            return res;
        } catch (Exception e) {
            setProgress("error", "", 0, 0, 0, 0, startedAt, "初始化失败：" + shorten(e.getMessage()));
            throw e;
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
     * 单轮批量评估入口（保留兼容旧脚本/旧单测调用）：等价于 rounds=1。
     */
    public List<EvalRecord> runBatchEval() {
        return executeRounds(1, newRunId()).roundRecords.get(0);
    }

    /**
     * 多轮重复评测（只执行、不写任何文件；/eval/summary 与 runEvaluation 共用）。
     * 返回 {formatVersion, runId, rounds, durationMs, dataset, summary, aggregate, stability, records, roundRecords}。
     */
    public Map<String, Object> runRounds(int rounds) {
        String runId = newRunId();
        RoundsOutcome o = executeRounds(rounds, runId);
        return assembleResult(runId, rounds, o, null);
    }

    /**
     * 完整跑批（/eval/run）：rounds 轮独立重复（每轮清缓存冷跑 + 热缓存复测）→ 根目录 CSV（最后一轮）
     * → 归档 eval_history/&lt;runId&gt;.json 与 &lt;runId&gt;.csv → 覆盖 rag_eval_last.json。
     */
    public Map<String, Object> runEvaluation(int rounds) throws Exception {
        String runId = newRunId();
        RoundsOutcome o = executeRounds(rounds, runId);
        File histDir = new File(HISTORY_DIR);
        if (!histDir.exists() && !histDir.mkdirs()) {
            throw new IllegalStateException("无法创建归档目录: " + HISTORY_DIR);
        }
        List<EvalRecord> lastRecords = o.roundRecords.get(o.roundRecords.size() - 1);
        // 根目录 CSV 仍为最后一轮逐题明细（32 列口径不变）；归档 CSV 含全部轮次（首列 round）
        exportCsv(lastRecords);
        exportRoundCsv(new File(histDir, runId + ".csv"), o.roundRecords);

        Map<String, Object> data = assembleResult(runId, rounds, o, histDir);
        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(data);
        writeText(new File(histDir, runId + ".json"), json);
        writeText(new File(RESULT_FILE), json);
        log.info("[eval] 评估结果已归档: {}/{}.json（{} 轮 × {} 题）并更新 {}",
                HISTORY_DIR, runId, rounds, lastRecords.size(), RESULT_FILE);
        return data;
    }

    private Map<String, Object> assembleResult(String runId, int rounds, RoundsOutcome o, File histDir) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("formatVersion", FORMAT_VERSION);
        data.put("runId", runId);
        data.put("savedAt", LocalDateTime.now().format(TIME_FMT));
        data.put("rounds", rounds);
        data.put("completedRounds", o.roundRecords.size());
        data.put("durationMs", o.durationMs);
        data.put("dataset", datasetInfo());
        if (histDir != null) {
            data.put("csv", CSV_FILE);
            data.put("archive", HISTORY_DIR + "/" + runId + ".json");
            data.put("archiveCsv", HISTORY_DIR + "/" + runId + ".csv");
        }
        data.put("summary", o.summary);
        data.put("aggregate", o.aggregate);
        data.put("stability", o.stability);
        data.put("records", o.roundRecords.get(o.roundRecords.size() - 1));
        data.put("roundRecords", o.roundRecords);
        return data;
    }

    private RoundsOutcome executeRounds(int rounds, String runId) {
        if (rounds < MIN_ROUNDS || rounds > MAX_ROUNDS) {
            throw new IllegalArgumentException("rounds 必须在 " + MIN_ROUNDS + "~" + MAX_ROUNDS + " 之间，当前=" + rounds);
        }
        beginRun();
        long startedAt = System.currentTimeMillis();
        EvalDataset ds = dataset();
        List<EvalDataset.Question> questions = ds.getQuestions();
        setProgress("run", runId, 1, rounds, 0, questions.size(), startedAt,
                "开始第 1/" + rounds + " 轮评测（共 " + questions.size() + " 题 × A/B）");
        try {
            List<List<EvalRecord>> roundRecords = new ArrayList<>();
            List<Map<String, Object>> roundSummaries = new ArrayList<>();
            List<Long> roundDurations = new ArrayList<>();
            log.info("[eval] 开始多轮评测: runId={}，{} 轮 × {} 题 × A/B 两线（每轮独立清缓存冷跑）",
                    runId, rounds, questions.size());
            for (int round = 1; round <= rounds; round++) {
                long roundStart = System.currentTimeMillis();
                cacheService.clear(); // 每轮都从冷缓存开始
                List<EvalRecord> records = new ArrayList<>();
                for (int qi = 0; qi < questions.size(); qi++) {
                    EvalDataset.Question q = questions.get(qi);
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
                    setProgress("run", runId, round, rounds, qi + 1, questions.size(), startedAt,
                            "第 " + round + "/" + rounds + " 轮进行中");
                    log.info("[eval] R{}/{} {} [{}] A: recall={} cov={} refused={} correct={} err={} {}ms | "
                                    + "B: recall={} cov={} refused={} correct={} err={} {}ms",
                            round, rounds, q.getId(), q.getCategory(), r.getARecallAt3(), r.getAFactCoverage(),
                            r.getARefused(), r.getACorrect(), r.getAError() != null, r.getATotalMs(),
                            r.getBRecallAt3(), r.getBFactCoverage(), r.getBRefused(), r.getBCorrect(),
                            r.getBError() != null, r.getBTotalMs());
                }
                // 热缓存复测：同题再次读 Redis，验证写入、命中与线路隔离（不影响本轮成绩与延迟）
                for (int i = 0; i < records.size(); i++) {
                    warmCacheProbe(questions.get(i), records.get(i), false);
                    warmCacheProbe(questions.get(i), records.get(i), true);
                }
                cacheService.clear(); // 评测答案不留在线上缓存，避免与业务问答串答案
                long roundDuration = Math.max(0, System.currentTimeMillis() - roundStart);
                roundRecords.add(records);
                roundSummaries.add(summary(records));
                roundDurations.add(roundDuration);
                log.info("[eval] 第 {}/{} 轮完成：{} 题，耗时 {}s", round, rounds, records.size(),
                        Math.round(roundDuration / 1000.0));
            }

            long durationMs = Math.max(0, System.currentTimeMillis() - startedAt);
            Map<String, Object> aggregate = aggregateRounds(roundSummaries);
            aggregate.put("perRound", perRound(roundSummaries, roundDurations));
            Map<String, Object> meanSummary = meanSummary(roundSummaries, aggregate);
            List<Map<String, Object>> stability = stabilityOf(roundRecords);

            RoundsOutcome o = new RoundsOutcome();
            o.roundRecords = roundRecords;
            o.roundSummaries = roundSummaries;
            o.roundDurations = roundDurations;
            o.summary = meanSummary;
            o.aggregate = aggregate;
            o.stability = stability;
            o.durationMs = durationMs;
            setProgress("done", runId, rounds, rounds, questions.size(), questions.size(), startedAt,
                    "完成 " + rounds + " 轮评测，总耗时 " + Math.round(durationMs / 1000.0) + "s");
            log.info("[eval] 多轮评测完成: runId={}，{} 轮，总耗时 {}s，评测缓存已清理",
                    runId, rounds, Math.round(durationMs / 1000.0));
            return o;
        } catch (RuntimeException e) {
            setProgress("error", runId, 0, rounds, 0, questions.size(), startedAt,
                    "评测失败：" + shorten(e.getMessage()));
            throw e;
        } finally {
            endRun();
        }
    }

    /** 当前/最近一次评测进度快照（/eval/progress 只读返回，不阻塞、不触发任何模型调用） */
    public Map<String, Object> progress() {
        Map<String, Object> m = new LinkedHashMap<>();
        synchronized (progressLock) {
            long now = System.currentTimeMillis();
            m.put("running", running.get());
            m.put("phase", pPhase);
            m.put("runId", pRunId);
            m.put("round", pRound);
            m.put("totalRounds", pTotalRounds);
            m.put("doneQuestions", pDoneQuestions);
            m.put("totalQuestions", pTotalQuestions);
            m.put("startedAt", pStartedAt > 0 ? formatTime(pStartedAt) : null);
            m.put("finishedAt", pFinishedAt > 0 ? formatTime(pFinishedAt) : null);
            m.put("elapsedMs", pStartedAt > 0 ? Math.max(0, (pFinishedAt > 0 ? pFinishedAt : now) - pStartedAt) : 0);
            m.put("message", pMessage);
        }
        return m;
    }

    private void setProgress(String phase, String runId, int round, int totalRounds, int doneQuestions,
                             int totalQuestions, long startedAt, String message) {
        synchronized (progressLock) {
            pPhase = phase == null ? "idle" : phase;
            pRunId = runId == null ? "" : runId;
            pRound = round;
            pTotalRounds = totalRounds;
            pDoneQuestions = doneQuestions;
            pTotalQuestions = totalQuestions;
            pStartedAt = startedAt;
            pMessage = message == null ? "" : message;
            pFinishedAt = ("done".equals(phase) || "error".equals(phase) || "idle".equals(phase))
                    ? System.currentTimeMillis() : 0;
        }
    }

    private static String formatTime(long epochMs) {
        return TIME_FMT.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault()));
    }

    /** 生成归档批次号 run-yyyyMMdd-HHmmss（同一秒冲突时追加 -2、-3…） */
    private String newRunId() {
        String base = "run-" + LocalDateTime.now().format(RUN_ID_FMT);
        String id = base;
        int n = 2;
        while (new File(HISTORY_DIR, id + ".json").exists()) {
            id = base + "-" + n++;
        }
        return id;
    }

    private static List<Map<String, Object>> perRound(List<Map<String, Object>> roundSummaries,
                                                      List<Long> roundDurations) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 0; i < roundSummaries.size(); i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("round", i + 1);
            m.put("durationMs", roundDurations.get(i));
            m.put("summary", roundSummaries.get(i));
            list.add(m);
        }
        return list;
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

    // ------------------------------------------------------------------ 多轮聚合与稳定度

    /**
     * 多轮汇总：对每轮的 summary 逐指标计算 均值 / 总体标准差(÷N) / 最小 / 最大。
     * 整型指标（耗时/计数）输出 Long，比率类输出 4 位小数 Double；null 样本跳过（整轮都为 null 则输出 null）。
     */
    public static Map<String, Object> aggregateRounds(List<Map<String, Object>> summaries) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rounds", summaries == null ? 0 : summaries.size());
        out.put("lineA", aggregateSection(summaries, "lineA"));
        out.put("lineB", aggregateSection(summaries, "lineB"));
        out.put("comparison", aggregateSection(summaries, "comparison"));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> aggregateSection(List<Map<String, Object>> summaries, String sectionKey) {
        Map<String, Object> section = new LinkedHashMap<>();
        if (summaries == null || summaries.isEmpty()) {
            return section;
        }
        LinkedHashSet<String> metrics = new LinkedHashSet<>();
        for (Map<String, Object> s : summaries) {
            Object part = s == null ? null : s.get(sectionKey);
            if (part instanceof Map<?, ?> mm) {
                for (Object k : mm.keySet()) {
                    metrics.add(String.valueOf(k));
                }
            }
        }
        for (String metric : metrics) {
            if ("note".equals(metric)) {
                continue; // 口径说明文字不参与数值聚合
            }
            List<Object> values = new ArrayList<>();
            for (Map<String, Object> s : summaries) {
                Object part = s == null ? null : s.get(sectionKey);
                if (part instanceof Map<?, ?> mm) {
                    Object v = ((Map<String, Object>) mm).get(metric);
                    if (v instanceof Number) {
                        values.add(v);
                    }
                }
            }
            section.put(metric, stats(values));
        }
        return section;
    }

    private static Map<String, Object> stats(List<Object> values) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (values == null || values.isEmpty()) {
            m.put("mean", null);
            m.put("std", null);
            m.put("min", null);
            m.put("max", null);
            return m;
        }
        boolean integral = true;
        double sum = 0;
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (Object o : values) {
            Number n = (Number) o;
            double d = n.doubleValue();
            sum += d;
            min = Math.min(min, d);
            max = Math.max(max, d);
            if (!(n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte)) {
                integral = false;
            }
        }
        int count = values.size();
        double mean = sum / count;
        double variance = 0;
        for (Object o : values) {
            double diff = ((Number) o).doubleValue() - mean;
            variance += diff * diff;
        }
        double std = Math.sqrt(variance / count); // 总体标准差
        if (integral) {
            m.put("mean", Math.round(mean));
            m.put("std", Math.round(std));
            m.put("min", Math.round(min));
            m.put("max", Math.round(max));
        } else {
            m.put("mean", EvalScorer.round4(mean));
            m.put("std", EvalScorer.round4(std));
            m.put("min", EvalScorer.round4(min));
            m.put("max", EvalScorer.round4(max));
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> meanSummary(List<Map<String, Object>> roundSummaries,
                                                   Map<String, Object> aggregate) {
        Map<String, Object> first = roundSummaries.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("questionCount", first.get("questionCount"));
        out.put("answerableCount", first.get("answerableCount"));
        out.put("unanswerableCount", first.get("unanswerableCount"));
        out.put("roundCount", roundSummaries.size());
        out.put("lineA", meansOf((Map<String, Object>) aggregate.get("lineA")));
        out.put("lineB", meansOf((Map<String, Object>) aggregate.get("lineB")));
        out.put("comparison", meansOf((Map<String, Object>) aggregate.get("comparison")));
        return out;
    }

    private static Map<String, Object> meansOf(Map<String, Object> section) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (section == null) {
            return out;
        }
        section.forEach((k, v) -> out.put(k, v instanceof Map<?, ?> mm ? mm.get("mean") : null));
        return out;
    }

    /**
     * 逐题多轮稳定度：统计每题在 N 轮中 A/B 各自答对、拒答、报错、热缓存命中的次数。
     * 用于发现单次评测中被偶然性掩盖的波动题（例如某题 3 轮里 B 只对 1 轮）。
     */
    public static List<Map<String, Object>> stabilityOf(List<List<EvalRecord>> roundRecords) {
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        if (roundRecords != null) {
            for (List<EvalRecord> round : roundRecords) {
                if (round == null) continue;
                for (EvalRecord r : round) {
                    String id = r.getId();
                    if (id == null) continue;
                    Map<String, Object> s = byId.get(id);
                    if (s == null) {
                        s = new LinkedHashMap<>();
                        s.put("id", id);
                        s.put("answerable", Boolean.TRUE.equals(r.getAnswerable()));
                        s.put("rounds", 0);
                        s.put("aCorrectRounds", 0);
                        s.put("bCorrectRounds", 0);
                        s.put("aRefusedRounds", 0);
                        s.put("bRefusedRounds", 0);
                        s.put("aErrorRounds", 0);
                        s.put("bErrorRounds", 0);
                        s.put("aWarmHitRounds", 0);
                        s.put("bWarmHitRounds", 0);
                        byId.put(id, s);
                    }
                    s.put("rounds", (Integer) s.get("rounds") + 1);
                    inc(s, "aCorrectRounds", correctOf(r, false));
                    inc(s, "bCorrectRounds", correctOf(r, true));
                    inc(s, "aRefusedRounds", refusedOf(r, false));
                    inc(s, "bRefusedRounds", refusedOf(r, true));
                    inc(s, "aErrorRounds", errorOf(r, false) != null);
                    inc(s, "bErrorRounds", errorOf(r, true) != null);
                    inc(s, "aWarmHitRounds", warmHitOf(r, false));
                    inc(s, "bWarmHitRounds", warmHitOf(r, true));
                }
            }
        }
        return new ArrayList<>(byId.values());
    }

    private static void inc(Map<String, Object> m, String key, boolean condition) {
        if (condition) {
            m.put(key, (Integer) m.get(key) + 1);
        }
    }

    // ------------------------------------------------------------------ 导出与读取

    /**
     * 导出最后一轮的逐题明细 CSV（带 UTF-8 BOM，Excel 直接打开不乱码；32 列口径不变）。
     * aScore / bScore 留空供人工抽检填 0~5 分；自动判定结果在 aCorrect / bCorrect 等列。
     */
    public String exportCsv(List<EvalRecord> list) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append(CSV_HEADER).append('\n');
        for (EvalRecord rec : list) {
            appendCsvRow(sb, rec);
        }
        writeCsvFile(new File(CSV_FILE), sb.toString());
        log.info("[eval] CSV 已导出: {}", CSV_FILE);
        return CSV_FILE;
    }

    /** 归档 CSV：全部轮次逐题明细，首列 round（1..N），其余 32 列与根目录 CSV 相同 */
    private void exportRoundCsv(File file, List<List<EvalRecord>> roundRecords) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("round,").append(CSV_HEADER).append('\n');
        for (int i = 0; i < roundRecords.size(); i++) {
            for (EvalRecord rec : roundRecords.get(i)) {
                sb.append(i + 1).append(',');
                appendCsvRow(sb, rec);
            }
        }
        writeCsvFile(file, sb.toString());
    }

    private static void appendCsvRow(StringBuilder sb, EvalRecord rec) {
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

    private static void writeCsvFile(File file, String body) throws Exception {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write(body);
        }
    }

    private static void writeText(File file, String text) throws Exception {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write(text);
        }
    }

    /**
     * 归档列表（按 runId 倒序，只返回摘要不返回逐题明细）：供前端归档列表展示。
     * limit 限制在 1~50；目录不存在或没有归档时返回空列表。
     */
    public List<Map<String, Object>> listHistory(int limit) {
        int lim = Math.max(1, Math.min(limit, 50));
        File dir = new File(HISTORY_DIR);
        File[] files = dir.listFiles((d, name) -> name.startsWith("run-") && name.endsWith(".json"));
        List<Map<String, Object>> out = new ArrayList<>();
        if (files == null || files.length == 0) {
            return out;
        }
        Arrays.sort(files, Comparator.comparing(File::getName).reversed());
        for (File f : files) {
            if (out.size() >= lim) break;
            try {
                Map<String, Object> m = objectMapper.readValue(f, new TypeReference<Map<String, Object>>() {});
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("runId", m.getOrDefault("runId", f.getName().replace(".json", "")));
                item.put("savedAt", m.get("savedAt"));
                item.put("rounds", m.getOrDefault("rounds", 1));
                item.put("completedRounds", m.getOrDefault("completedRounds", m.getOrDefault("rounds", 1)));
                item.put("durationMs", m.get("durationMs"));
                item.put("summary", m.get("summary"));
                item.put("csv", m.get("csv"));
                item.put("archive", HISTORY_DIR + "/" + f.getName());
                out.add(item);
            } catch (Exception e) {
                log.warn("[eval] 读取归档失败 {}: {}", f.getName(), e.getMessage());
            }
        }
        return out;
    }

    /** 读取某次归档的完整结果（含逐题/逐轮明细）；runId 非法或文件不存在返回 null */
    public Map<String, Object> loadHistory(String runId) {
        if (!isValidRunId(runId)) {
            return null;
        }
        File f = new File(HISTORY_DIR, runId + ".json");
        if (!f.isFile()) {
            return null;
        }
        try {
            Map<String, Object> m = objectMapper.readValue(f, new TypeReference<Map<String, Object>>() {});
            m.putIfAbsent("rounds", 1);
            try {
                m.put("dataset", datasetInfo());
            } catch (Exception ignored) {
                // 评测集读取失败时不覆盖原 dataset
            }
            m.put("source", HISTORY_DIR + "/" + runId + ".json");
            return m;
        } catch (Exception e) {
            log.warn("[eval] 读取归档失败 {}: {}", runId, e.getMessage());
            return null;
        }
    }

    /** 归档批次号只允许 run-yyyyMMdd-HHmmss（可带 -2 等冲突后缀），防止路径穿越 */
    public static boolean isValidRunId(String runId) {
        return runId != null && RUN_ID_PATTERN.matcher(runId).matches();
    }

    /**
     * 读取最近一次评估结果；文件不存在或损坏返回 null。
     * 旧格式（formatVersion &lt; 2 或没有版本号）会附带 legacy=true，前端据此提示重跑，不冒充新口径；
     * v2（单轮 40 题）仍可读，缺省按 1 轮处理；v3 为多轮 + 归档格式。
     */
    public Map<String, Object> loadLastResult() {
        File f = new File(RESULT_FILE);
        if (!f.exists()) {
            return null;
        }
        try {
            Map<String, Object> m = objectMapper.readValue(f, new TypeReference<Map<String, Object>>() {});
            Object fv = m.get("formatVersion");
            int version = fv instanceof Number num ? num.intValue() : 1;
            if (isLegacyVersion(version)) {
                m.putIfAbsent("formatVersion", 1);
                m.put("legacy", true);
            } else {
                m.putIfAbsent("rounds", 1);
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

    /** formatVersion &lt; 2 为旧 6 题人工打分口径（legacy）；2 及以上均按 40 题新口径展示 */
    public static boolean isLegacyVersion(int version) {
        return version < MIN_SUPPORTED_VERSION;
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

    private static final class RoundsOutcome {
        List<List<EvalRecord>> roundRecords;
        List<Map<String, Object>> roundSummaries;
        List<Long> roundDurations;
        Map<String, Object> summary;
        Map<String, Object> aggregate;
        List<Map<String, Object>> stability;
        long durationMs;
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
