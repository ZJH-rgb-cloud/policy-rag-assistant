package com.policy.rag.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.policy.rag.dto.EvalRecord;
import com.policy.rag.dto.RagSearchResult;
import com.policy.rag.util.OllamaClient;
import com.policy.rag.util.QdrantBClient;
import com.policy.rag.util.QdrantClient;
import com.policy.rag.util.SiliconFlowClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG A/B 双链路评估服务（毕业设计对比实验用）。
 *
 * 直接编排底层 client，把「检索」与「生成」两个阶段分开精确计时：
 *   检索耗时 = 问题向量化 + Qdrant topK 召回
 *   生成耗时 = 大模型基于上下文生成答案
 *
 * 接入实际跑通的接口体系：
 *   A 线 = SiliconFlowClient + QdrantClient（policy_docs, 1024维）
 *   B 线 = OllamaClient     + QdrantBClient（policy_doc_b, 768维）
 */
@Service
public class EvalService {

    private static final Logger log = LoggerFactory.getLogger(EvalService.class);

    private final SiliconFlowClient siliconFlowClient;
    private final QdrantClient qdrantClient;
    private final OllamaClient ollamaClient;
    private final QdrantBClient qdrantBClient;
    private final RagService ragService;
    private final OllamaRagService ollamaRagService;

    /** 召回条数，与线上 ask()/chat() 保持一致 */
    private static final int TOP_K = 3;

    /** 评估导出的 CSV 文件名（写在项目根目录） */
    public static final String CSV_FILE = "rag_eval_result.csv";

    /** 最近一次评估结果的文件名（前端可视化面板打开时直接读取，避免每次重跑评估） */
    public static final String RESULT_FILE = "rag_eval_last.json";

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * A/B 公平对比用的统一测试文档。
     * 两条链路必须先 /eval/init 灌入同一份文档，再 /eval/run，否则库存不同无法比较。
     */
    public static final String TEST_DOC =
            "根据2025年高新区企业扶持政策，通过认定的高新技术企业可获得一次性研发补贴50000元人民币，" +
            "申请截止日期为2025年12月31日。申请材料包括营业执照、纳税记录和研发费用专项审计报告。" +
            "符合条件的科技型中小企业可申请最高20万元的科技贷款贴息，贴息期限最长2年。" +
            "企业需在高新区注册满一年以上，且近两年无重大违法违规记录。";

    /**
     * 固定测试问题集（均能从 TEST_DOC 找到答案，便于人工打分）。
     */
    public static final List<String> TEST_QUESTIONS = List.of(
            "高新技术企业一次性研发补贴多少钱？",
            "申请研发补贴需要哪些材料？",
            "研发补贴的申请截止日期是什么时候？",
            "科技型中小企业最高可申请多少贴息？",
            "贷款贴息期限最长多久？",
            "企业申请需要满足哪些资质条件？"
    );

    public EvalService(SiliconFlowClient siliconFlowClient, QdrantClient qdrantClient,
                       OllamaClient ollamaClient, QdrantBClient qdrantBClient,
                       RagService ragService, OllamaRagService ollamaRagService) {
        this.siliconFlowClient = siliconFlowClient;
        this.qdrantClient = qdrantClient;
        this.ollamaClient = ollamaClient;
        this.qdrantBClient = qdrantBClient;
        this.ragService = ragService;
        this.ollamaRagService = ollamaRagService;
    }

    /**
     * 初始化：清空 A/B 两库并灌入同一份测试文档，保证对比公平。
     */
    public Map<String, Object> initTestData() {
        log.info("[eval] 重置并灌入统一测试文档...");
        qdrantClient.ensureCollection();
        qdrantBClient.ensureCollection();
        qdrantClient.clearCollection();
        qdrantBClient.clearCollection();

        int aChunks = ragService.loadText(TEST_DOC, 300);
        int bChunks = ollamaRagService.ingest(TEST_DOC, 300);

        Map<String, Object> res = new java.util.HashMap<>();
        res.put("aChunks", aChunks);
        res.put("bChunks", bChunks);
        res.put("aPoints", qdrantClient.countPoints());
        res.put("bPoints", qdrantBClient.countPoints());
        res.put("message", "A/B 两库已灌入相同测试文档");
        log.info("[eval] 初始化完成: A={}块/{}点, B={}块/{}点",
                aChunks, res.get("aPoints"), bChunks, res.get("bPoints"));
        return res;
    }

    /**
     * 单独检索（不入数据库、不生成）：用于外部查看召回片段与分数。
     */
    public RagSearchResult searchOnly(String question, boolean useB) {
        RagSearchResult res = new RagSearchResult();
        res.setQuestion(question);
        long start = System.currentTimeMillis();
        List<String> chunks = new ArrayList<>();
        List<Double> scores = new ArrayList<>();
        if (useB) {
            List<Float> qv = ollamaClient.embed(question);
            for (Map<String, Object> hit : qdrantBClient.searchWithScores(qv, TOP_K)) {
                chunks.add((String) hit.get("content"));
                scores.add(((Number) hit.get("score")).doubleValue());
            }
        } else {
            List<Float> qv = siliconFlowClient.embed(question);
            for (Map<String, Object> hit : qdrantClient.searchWithScores(qv, TOP_K)) {
                chunks.add((String) hit.get("content"));
                scores.add(((Number) hit.get("score")).doubleValue());
            }
        }
        res.setSearchCostMs(System.currentTimeMillis() - start);
        res.setChunks(chunks);
        res.setScores(scores);
        return res;
    }

    /**
     * 跑一条问题的某一侧链路，分阶段计时。
     */
    private void evalOne(EvalRecord r, String question, boolean useB) {
        // ---------- 检索阶段 ----------
        long s0 = System.currentTimeMillis();
        RagSearchResult search = searchOnly(question, useB);
        long searchMs = System.currentTimeMillis() - s0;
        String context = String.join("\n\n", search.getChunks());

        // ---------- 生成阶段 ----------
        long g0 = System.currentTimeMillis();
        String answer;
        if (useB) {
            answer = ollamaClient.chat(question, context);
        } else {
            answer = siliconFlowClient.chat(question, context);
        }
        long genMs = System.currentTimeMillis() - g0;

        if (useB) {
            r.setBSearchMs(searchMs);
            r.setBGenMs(genMs);
            r.setBTotalMs(searchMs + genMs);
            r.setBAnswer(answer);
        } else {
            r.setASearchMs(searchMs);
            r.setAGenMs(genMs);
            r.setATotalMs(searchMs + genMs);
            r.setAAnswer(answer);
        }
    }

    /**
     * 批量评估：对每条问题分别跑 A、B，采集耗时与答案。
     */
    public List<EvalRecord> runBatchEval() {
        List<EvalRecord> records = new ArrayList<>();
        for (String q : TEST_QUESTIONS) {
            EvalRecord r = new EvalRecord();
            r.setQuestion(q);
            // A、B 两条链路分开捕获：一条失败不影响另一条采集数据
            try {
                evalOne(r, q, false); // A
            } catch (Exception e) {
                log.error("[eval] A 线评估失败: {} - {}", q, e.getMessage());
                r.setAAnswer("ERROR: " + e.getMessage());
            }
            try {
                evalOne(r, q, true);  // B
            } catch (Exception e) {
                log.error("[eval] B 线评估失败: {} - {}", q, e.getMessage());
                r.setBAnswer("ERROR: " + e.getMessage());
            }
            records.add(r);
            log.info("[eval] 完成: {} | A检索{}ms/生成{}ms | B检索{}ms/生成{}ms",
                    q, r.getASearchMs(), r.getAGenMs(), r.getBSearchMs(), r.getBGenMs());
        }
        return records;
    }

    /**
     * 导出 CSV（带 UTF-8 BOM，Excel 直接打开不乱码）。
     * aScore/bScore 列留空，供人工打分后填写。
     */
    public String exportCsv(List<EvalRecord> list) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("question,aSearchMs,aGenMs,aTotalMs,aAnswer,bSearchMs,bGenMs,bTotalMs,bAnswer,aScore,bScore\n");
        for (EvalRecord rec : list) {
            sb.append(csvCell(rec.getQuestion())).append(',')
              .append(rec.getASearchMs()).append(',')
              .append(rec.getAGenMs()).append(',')
              .append(rec.getATotalMs()).append(',')
              .append(csvCell(rec.getAAnswer())).append(',')
              .append(rec.getBSearchMs()).append(',')
              .append(rec.getBGenMs()).append(',')
              .append(rec.getBTotalMs()).append(',')
              .append(csvCell(rec.getBAnswer())).append(',')
              .append(',').append('\n'); // aScore,bScore 留空
        }
        // 写 BOM + 内容
        try (Writer w = new OutputStreamWriter(new FileOutputStream(CSV_FILE), StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write(sb.toString());
        }
        log.info("[eval] CSV 已导出: {}", CSV_FILE);
        return CSV_FILE;
    }

    /** CSV 单元格转义：双引号翻倍，整格加引号 */
    private String csvCell(String s) {
        if (s == null) s = "";
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    /**
     * 保存最近一次评估结果（/eval/run 成功后调用），供前端“评测可视化”面板读取。
     */
    public void saveLastResult(Map<String, Object> data) {
        try {
            Map<String, Object> wrap = new LinkedHashMap<>(data);
            wrap.put("savedAt", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(new File(RESULT_FILE), wrap);
            log.info("[eval] 最近一次评估结果已保存: {}", RESULT_FILE);
        } catch (Exception e) {
            log.warn("[eval] 保存评估结果失败: {}", e.getMessage());
        }
    }

    /**
     * 读取最近一次评估结果；文件不存在或损坏返回 null。
     */
    public Map<String, Object> loadLastResult() {
        File f = new File(RESULT_FILE);
        if (!f.exists()) {
            return null;
        }
        try {
            Map<String, Object> m = objectMapper.readValue(f, new TypeReference<Map<String, Object>>() {});
            m.put("source", RESULT_FILE);
            return m;
        } catch (Exception e) {
            log.warn("[eval] 读取评估结果失败: {}", e.getMessage());
            return null;
        }
    }

    /** 汇总平均值，直接用于论文表格 */
    public Map<String, Object> summary(List<EvalRecord> list) {
        int n = list.size();
        if (n == 0) return Map.of();
        long aS = 0, aG = 0, bS = 0, bG = 0;
        for (EvalRecord r : list) {
            aS += r.getASearchMs(); aG += r.getAGenMs();
            bS += r.getBSearchMs(); bG += r.getBGenMs();
        }
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("questionCount", n);
        m.put("avgASearchMs", Math.round((double) aS / n));
        m.put("avgAGenMs", Math.round((double) aG / n));
        m.put("avgATotalMs", Math.round((double) (aS + aG) / n));
        m.put("avgBSearchMs", Math.round((double) bS / n));
        m.put("avgBGenMs", Math.round((double) bG / n));
        m.put("avgBTotalMs", Math.round((double) (bS + bG) / n));
        return m;
    }
}
