package com.policy.rag.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * EvalScorer 单元测试：归一化、拒答正则、要点覆盖、Recall@3、最近秩百分位与四舍五入。
 */
class EvalScorerTest {

    @Test
    void normalizeUnifiesWidthCaseAndPunctuation() {
        assertEquals("50000元abc", EvalScorer.normalize(" ５０，０００ 元。ABC "));
        assertEquals("", EvalScorer.normalize(null));
        assertEquals("高新区人才安居补贴", EvalScorer.normalize("高新区，人才安居补贴。"));
    }

    @Test
    void refusesWhenAnswerAdmitsMissingInformation() {
        assertTrue(EvalScorer.isRefused("根据现有政策文件无法回答该问题。"));
        assertTrue(EvalScorer.isRefused("政策内容中没有提及合作银行的信息。"));
        assertTrue(EvalScorer.isRefused("很抱歉，根据提供的政策内容，没有提及高新区研发补贴政策的咨询电话。"));
        assertTrue(EvalScorer.isRefused("没有直接提到咨询电话"));
        assertTrue(EvalScorer.isRefused("该时间安排未明确指出。"));
        assertTrue(EvalScorer.isRefused("没有相关信息，不得编造。"));
        // 2026-12-26 多轮归档回测补充：「无法提供 / 无法获取」「数据没有更新」也是明确拒答
        assertTrue(EvalScorer.isRefused("对不起，我无法提供2026年东莞市城乡居民基本医疗保险个人缴费标准的具体信息。"));
        assertTrue(EvalScorer.isRefused("很抱歉，我们无法获取高新区研发补贴政策的咨询电话。"));
        assertTrue(EvalScorer.isRefused("根据我当前掌握的信息，东莞市2026年缴费标准数据没有更新，建议咨询当地社保部门。"));
    }

    @Test
    void guessesAndNormalAnswersAreNotRefusal() {
        assertFalse(EvalScorer.isRefused("高新区人才安居补贴分两年等额发放。"));
        assertFalse(EvalScorer.isRefused("通常情况下，同一种类型的补贴可能不支持叠加享受。"));
        assertFalse(EvalScorer.isRefused("受理部门应该是高新区商务局。"));
        assertFalse(EvalScorer.isRefused("未在规定时间内提供材料的，视为自动放弃申请。"));
        assertFalse(EvalScorer.isRefused(""));
        assertFalse(EvalScorer.isRefused(null), "空答案属于异常/无输出，不算拒答");
    }

    @Test
    void factCoverageCountsMatchedGroupsAndSynonyms() {
        List<String> groups = List.of("100万|1000000|一百万", "营业执照|营业执照副本", "纳税记录");
        assertEquals(1.0, EvalScorer.factCoverage("最高奖励1000000元，需提供营业执照副本和纳税记录。", groups), 1e-9);
        assertEquals(2.0 / 3.0, EvalScorer.factCoverage("最高100万元，需提供营业执照。", groups), 1e-9);
        assertEquals(0.0, EvalScorer.factCoverage("不知道", groups), 1e-9);
        assertEquals(0.0, EvalScorer.factCoverage("任何内容", List.of()), 1e-9);
        assertEquals(0.0, EvalScorer.factCoverage(null, groups), 1e-9);
    }

    @Test
    void recallAt3OnlyLooksAtFirstThreeRetrievalSlots() {
        assertEquals(1.0, EvalScorer.recallAt3(List.of("gx-rd", "other", "x"), List.of("gx-rd")), 1e-9);
        assertEquals(0.0, EvalScorer.recallAt3(List.of("a", "b", "c", "gx-rd"), List.of("gx-rd")), 1e-9,
                "第 4 位命中不算 Recall@3");
        assertEquals(0.0, EvalScorer.recallAt3(List.of("a", "a", "a", "gx-rd"), List.of("gx-rd")), 1e-9,
                "前 3 个位置被重复文档占满时，第 4 个位置不能递补");
        assertEquals(0.5, EvalScorer.recallAt3(List.of("a", "b", "c"), List.of("a", "d")), 1e-9);
        assertEquals(1.0, EvalScorer.recallAt3(List.of("a", "b"), List.of("a", "b")), 1e-9);
        assertNull(EvalScorer.recallAt3(List.of("a"), List.of()), "应拒答题无期望文档");
    }

    @Test
    void percentileUsesNearestRank() {
        List<Long> samples = List.of(10L, 20L, 30L, 40L, 100L);
        assertEquals(30L, EvalScorer.percentile(samples, 0.50));
        assertEquals(100L, EvalScorer.percentile(samples, 0.95));
        assertEquals(10L, EvalScorer.percentile(samples, 0.10));
        assertEquals(7L, EvalScorer.percentile(List.of(7L), 0.95));
        assertNull(EvalScorer.percentile(List.of(), 0.95));
        assertNull(EvalScorer.percentile(null, 0.95));
    }

    @Test
    void round4RemovesFloatingNoise() {
        assertEquals(0.3333, EvalScorer.round4(1.0 / 3.0), 1e-12);
        assertEquals(0.6667, EvalScorer.round4(2.0 / 3.0), 1e-12);
        assertEquals(0.0625, EvalScorer.round4(0.0625), 1e-12);
        assertEquals(0.0, EvalScorer.round4(0.0), 1e-12);
    }
}
