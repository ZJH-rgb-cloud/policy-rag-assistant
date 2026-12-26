package com.policy.rag.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * IntentRouter 单元测试：天气 → 联网 → 直答 的规则顺序、日期偏移与城市提取。
 */
class IntentRouterTest {

    private final IntentRouter router = new IntentRouter();

    @Test
    void weatherQuestionRoutesToWeather() {
        assertEquals(IntentRouter.Intent.WEATHER, router.route("东莞今天天气怎么样"));
        assertTrue(router.isWeather("今天会下雨吗"));
    }

    @Test
    void followUpWeatherQuestionIsRecognized() {
        assertTrue(router.isWeather("那后天呢"), "多轮追问「那后天呢」应继续走天气工具");
        assertEquals(IntentRouter.Intent.WEATHER, router.route("明天呢"));
    }

    @Test
    void latestPolicyQuestionRoutesToWebSearch() {
        assertEquals(IntentRouter.Intent.WEB, router.route("2026年东莞人才补贴最新政策是什么"));
        assertTrue(router.needsWeb("今年创业补贴申请条件"));
    }

    @Test
    void smallTalkRoutesToGeneral() {
        assertEquals(IntentRouter.Intent.GENERAL, router.route("给我讲个笑话"));
        assertEquals(IntentRouter.Intent.GENERAL, router.route("你好"));
        assertFalse(router.needsWeb("你好"));
    }

    @Test
    void dayOffsetRecognizesTodayTomorrowAndAfter() {
        assertEquals(0, router.dayOffset("今天天气"));
        assertEquals(1, router.dayOffset("明天会下雨吗"));
        assertEquals(2, router.dayOffset("后天温度"));
        assertEquals(3, router.dayOffset("大后天怎么样"));
        assertEquals(0, router.dayOffset(null));
    }

    @Test
    void extractCityFromWeatherQuestion() {
        assertEquals("东莞", router.extractCity("东莞今天天气怎么样"));
        assertEquals("东莞", router.extractCity("东莞的天气怎么样"));
        assertEquals("北京", router.extractCity("北京市今天天气"));
        assertNull(router.extractCity("今天天气"), "没有城市信息应返回 null，由助手继续追问城市");
    }
}
