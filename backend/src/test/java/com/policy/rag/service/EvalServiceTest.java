package com.policy.rag.service;

import com.policy.rag.dto.EvalRecord;
import com.policy.rag.util.TextSplitter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * EvalService 汇总指标单元测试（纯计算，不连 Redis/MySQL/Qdrant/模型，不写文件）。
 */
class EvalServiceTest {

    private EvalService service() {
        return new EvalService(null, null, null, null, new TextSplitter(), null);
    }

    @Test
    void summaryComputesRatesLatencyAndComparison() {
        // 第 1 题：可答，A 正确；B 召回/要点/判定都失败，且生成报错（不计延迟）
        EvalRecord q1 = new EvalRecord();
        q1.setId("Q01");
        q1.setAnswerable(true);
        q1.setARecallAt3(1.0);
        q1.setAFactCoverage(1.0);
        q1.setARefused(false);
        q1.setACorrect(true);
        q1.setASearchMs(20);
        q1.setAGenMs(80);
        q1.setATotalMs(100);
        q1.setAColdCacheHit(false);
        q1.setAWarmCacheHit(true);
        q1.setAWarmCacheMs(2L);
        q1.setBRecallAt3(0.0);
        q1.setBFactCoverage(0.0);
        q1.setBRefused(false);
        q1.setBCorrect(false);
        q1.setBSearchMs(10);
        q1.setBGenMs(190);
        q1.setBTotalMs(200);
        q1.setBError("timeout");
        q1.setBColdCacheHit(false);
        q1.setBWarmCacheHit(false);

        // 第 2 题：库外应拒答，A 正确拒答；B 未拒答（按答错计）
        EvalRecord q2 = new EvalRecord();
        q2.setId("Q02");
        q2.setAnswerable(false);
        q2.setARefused(true);
        q2.setACorrect(true);
        q2.setASearchMs(30);
        q2.setAGenMs(270);
        q2.setATotalMs(300);
        q2.setAWarmCacheHit(true);
        q2.setAWarmCacheMs(4L);
        q2.setBRefused(false);
        q2.setBCorrect(false);
        q2.setBSearchMs(40);
        q2.setBGenMs(360);
        q2.setBTotalMs(400);
        q2.setBWarmCacheHit(true);
        q2.setBWarmCacheMs(6L);

        Map<String, Object> s = service().summary(List.of(q1, q2));
        assertEquals(2, s.get("questionCount"));
        assertEquals(1, s.get("answerableCount"));
        assertEquals(1, s.get("unanswerableCount"));

        @SuppressWarnings("unchecked")
        Map<String, Object> a = (Map<String, Object>) s.get("lineA");
        assertEquals(1.0, (Double) a.get("recallAt3"), 1e-9);
        assertEquals(1.0, (Double) a.get("answerAccuracy"), 1e-9);
        assertEquals(1.0, (Double) a.get("factCoverage"), 1e-9);
        assertEquals(1.0, (Double) a.get("refusalRate"), 1e-9);
        assertEquals(0.0, (Double) a.get("falseRefusalRate"), 1e-9);
        assertEquals(1.0, (Double) a.get("overallAccuracy"), 1e-9);
        assertEquals(0, a.get("errorCount"));
        assertEquals(2, a.get("successCount"));
        assertEquals(25L, a.get("avgSearchMs"));
        assertEquals(175L, a.get("avgGenMs"));
        assertEquals(200L, a.get("avgTotalMs"));
        assertEquals(20L, a.get("p50SearchMs"));
        assertEquals(30L, a.get("p95SearchMs"));
        assertEquals(100L, a.get("p50TotalMs"));
        assertEquals(300L, a.get("p95TotalMs"));
        assertEquals(0.0, (Double) a.get("coldCacheHitRate"), 1e-9);
        assertEquals(1.0, (Double) a.get("warmCacheHitRate"), 1e-9);
        assertEquals(3L, a.get("warmAvgCacheMs"));

        @SuppressWarnings("unchecked")
        Map<String, Object> b = (Map<String, Object>) s.get("lineB");
        assertEquals(0.0, (Double) b.get("recallAt3"), 1e-9);
        assertEquals(0.0, (Double) b.get("answerAccuracy"), 1e-9);
        assertEquals(0.0, (Double) b.get("refusalRate"), 1e-9);
        assertEquals(0.0, (Double) b.get("overallAccuracy"), 1e-9);
        assertEquals(1, b.get("errorCount"));
        assertEquals(1, b.get("successCount"));
        assertEquals(40L, b.get("avgSearchMs"), "错误样本应从平均检索耗时中排除");
        assertEquals(360L, b.get("avgGenMs"));
        assertEquals(400L, b.get("avgTotalMs"));
        assertEquals(400L, b.get("p50TotalMs"));
        assertEquals(400L, b.get("p95TotalMs"));
        assertEquals(0.5, (Double) b.get("warmCacheHitRate"), 1e-9);
        assertEquals(6L, b.get("warmAvgCacheMs"));

        @SuppressWarnings("unchecked")
        Map<String, Object> c = (Map<String, Object>) s.get("comparison");
        assertEquals(2.0, (Double) c.get("latencyRatioBOverA"), 1e-9);
        assertEquals(-1.0, (Double) c.get("recallDelta"), 1e-9);
        assertEquals(-1.0, (Double) c.get("accuracyDelta"), 1e-9);
        assertEquals(-1.0, (Double) c.get("refusalDelta"), 1e-9);
        assertEquals(100L, c.get("p95DeltaMs"));
    }

    @Test
    void summaryOfEmptyListReturnsEmptyMap() {
        assertTrue(service().summary(List.of()).isEmpty());
        assertTrue(service().summary(null).isEmpty());
    }

    /** 构造一道可答题：A 总是对；B 的答对与否、A 总耗时由参数控制 */
    private EvalRecord answerableRecord(String id, long aTotalMs, boolean bCorrect) {
        EvalRecord r = new EvalRecord();
        r.setId(id);
        r.setAnswerable(true);
        r.setARecallAt3(1.0);
        r.setAFactCoverage(1.0);
        r.setARefused(false);
        r.setACorrect(true);
        r.setASearchMs(aTotalMs / 2);
        r.setAGenMs(aTotalMs - aTotalMs / 2);
        r.setATotalMs(aTotalMs);
        r.setAWarmCacheHit(true);
        r.setAWarmCacheMs(1L);
        r.setBRecallAt3(bCorrect ? 1.0 : 0.0);
        r.setBFactCoverage(bCorrect ? 1.0 : 0.0);
        r.setBRefused(false);
        r.setBCorrect(bCorrect);
        r.setBSearchMs(20);
        r.setBGenMs(180);
        r.setBTotalMs(200);
        r.setBWarmCacheHit(true);
        r.setBWarmCacheMs(2L);
        return r;
    }

    @Test
    void aggregateRoundsComputesMeanStdMinMax() {
        EvalService svc = service();
        // 3 轮：A 平均总耗时 100 / 200 / 300；B 正确率 1 / 0 / 1（底下一题固定 B 平均总耗时 200）
        Map<String, Object> s1 = svc.summary(List.of(answerableRecord("Q01", 100, true)));
        Map<String, Object> s2 = svc.summary(List.of(answerableRecord("Q01", 200, false)));
        Map<String, Object> s3 = svc.summary(List.of(answerableRecord("Q01", 300, true)));
        List<Map<String, Object>> rounds = List.of(s1, s2, s3);

        Map<String, Object> agg = EvalService.aggregateRounds(rounds);
        assertEquals(3, agg.get("rounds"));

        @SuppressWarnings("unchecked")
        Map<String, Object> lineA = (Map<String, Object>) agg.get("lineA");
        @SuppressWarnings("unchecked")
        Map<String, Object> aTotal = (Map<String, Object>) lineA.get("avgTotalMs");
        assertEquals(200L, aTotal.get("mean"));
        assertEquals(82L, aTotal.get("std"), "总体标准差 sqrt(20000/3)≈81.65 → 整型取 82");
        assertEquals(100L, aTotal.get("min"));
        assertEquals(300L, aTotal.get("max"));
        @SuppressWarnings("unchecked")
        Map<String, Object> aAcc = (Map<String, Object>) lineA.get("answerAccuracy");
        assertEquals(1.0, (Double) aAcc.get("mean"), 1e-9);
        assertEquals(0.0, (Double) aAcc.get("std"), 1e-9);

        @SuppressWarnings("unchecked")
        Map<String, Object> lineB = (Map<String, Object>) agg.get("lineB");
        @SuppressWarnings("unchecked")
        Map<String, Object> bAcc = (Map<String, Object>) lineB.get("answerAccuracy");
        assertEquals(0.6667, (Double) bAcc.get("mean"), 1e-9);
        assertEquals(0.4714, (Double) bAcc.get("std"), 1e-9, "sqrt(2/9)≈0.4714");
        assertEquals(0.0, (Double) bAcc.get("min"), 1e-9);
        assertEquals(1.0, (Double) bAcc.get("max"), 1e-9);
        @SuppressWarnings("unchecked")
        Map<String, Object> bTotal = (Map<String, Object>) lineB.get("avgTotalMs");
        assertEquals(200L, bTotal.get("mean"));
        assertEquals(0L, bTotal.get("std"));

        // summary（前端主表口径）= 各轮均值
        Map<String, Object> mean = EvalService.meanSummary(rounds, agg);
        assertEquals(1, mean.get("questionCount"));
        assertEquals(3, mean.get("roundCount"));
        @SuppressWarnings("unchecked")
        Map<String, Object> meanA = (Map<String, Object>) mean.get("lineA");
        @SuppressWarnings("unchecked")
        Map<String, Object> meanB = (Map<String, Object>) mean.get("lineB");
        assertEquals(200L, meanA.get("avgTotalMs"));
        assertEquals(0.6667, (Double) meanB.get("answerAccuracy"), 1e-9);

        assertTrue(EvalService.aggregateRounds(List.of()).get("lineA") instanceof Map);
    }

    @Test
    void stabilityCountsAcrossRounds() {
        EvalRecord r1 = answerableRecord("Q01", 100, true);
        r1.setBWarmCacheHit(true);
        EvalRecord r2 = answerableRecord("Q01", 120, false);
        r2.setBWarmCacheHit(false);
        r2.setBError("timeout");
        // 应拒答题：第 1 轮 A/B 都拒答；第 2 轮 A 拒答、B 硬答
        EvalRecord u1 = new EvalRecord();
        u1.setId("Q02");
        u1.setAnswerable(false);
        u1.setARefused(true);
        u1.setACorrect(true);
        u1.setBRefused(true);
        u1.setBCorrect(true);
        EvalRecord u2 = new EvalRecord();
        u2.setId("Q02");
        u2.setAnswerable(false);
        u2.setARefused(true);
        u2.setACorrect(true);
        u2.setBRefused(false);
        u2.setBCorrect(false);

        List<Map<String, Object>> st = EvalService.stabilityOf(List.of(List.of(r1, u1), List.of(r2, u2)));
        assertEquals(2, st.size());
        Map<String, Object> q1 = st.get(0);
        assertEquals("Q01", q1.get("id"));
        assertEquals(2, q1.get("rounds"));
        assertEquals(2, q1.get("aCorrectRounds"));
        assertEquals(1, q1.get("bCorrectRounds"));
        assertEquals(1, q1.get("bWarmHitRounds"));
        assertEquals(1, q1.get("bErrorRounds"));
        Map<String, Object> q2 = st.get(1);
        assertEquals("Q02", q2.get("id"));
        assertEquals(false, q2.get("answerable"));
        assertEquals(2, q2.get("aCorrectRounds"));
        assertEquals(1, q2.get("bCorrectRounds"));
        assertEquals(1, q2.get("bRefusedRounds"));
    }

    @Test
    void legacyVersionAndRunIdValidation() {
        assertTrue(EvalService.isLegacyVersion(0));
        assertTrue(EvalService.isLegacyVersion(1));
        assertFalse(EvalService.isLegacyVersion(2));
        assertFalse(EvalService.isLegacyVersion(3));

        assertTrue(EvalService.isValidRunId("run-20261226-183000"));
        assertTrue(EvalService.isValidRunId("run-20261226-183000-2"));
        assertFalse(EvalService.isValidRunId("run-20261226-183000/../x"));
        assertFalse(EvalService.isValidRunId("run-abc"));
        assertFalse(EvalService.isValidRunId(""));
        assertFalse(EvalService.isValidRunId(null));
    }
}
