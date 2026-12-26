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
}
