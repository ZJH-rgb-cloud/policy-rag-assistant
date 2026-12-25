package com.policy.rag.service;

import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * 智能助手「未命中本地库」后的轻量意图路由（2026-12-23 新增）。
 *
 * 顺序：天气 → 联网（时效/政策类问题）→ 通用直答。
 * 规则优先、零额外模型调用；拿不准的归到「通用直答」（模型自己答并标注来源）。
 */
@Component
public class IntentRouter {

    public enum Intent { WEATHER, WEB, GENERAL }

    /** 天气相关词 */
    private static final String[] WEATHER_WORDS = {
            "天气", "气温", "温度", "下雨", "降雨", "有雨", "雨吗", "下雪", "台风", "冷不冷", "热不热",
            "多少度", "穿什么", "穿衣", "风力", "空气质量", "湿度", "紫外线", "带伞", "预报", "雾霾", "霾"
    };

    /** 时效 / 新动向类词：出现即倾向联网搜索 */
    private static final String[] WEB_TIME_WORDS = {
            "最新", "今年", "明年", "本月", "这周", "本周", "近期", "最近", "新闻", "新规", "新政",
            "新政策", "出台", "上调", "下调", "调整", "发布", "通告", "公告", "通知", "2026", "2027", "2028"
    };

    /** 政策 / 办事类词：本地库没命中时优先联网找官方信息 */
    private static final String[] WEB_POLICY_WORDS = {
            "政策", "补贴", "人才", "申请", "办理", "条件", "规定", "办法", "细则", "标准", "流程",
            "材料", "资格", "认定", "奖励", "资助", "社保", "公积金", "户口", "落户", "居住证",
            "营业执照", "税务", "个税", "创业", "就业", "毕业生", "应届", "档案", "职称", "考试",
            "报名", "分数线", "公租房", "低保", "医保", "养老", "生育", "工伤", "申领", "备案", "审批", "许可"
    };

    /** 提取城市名时先剔除的词语（按长词优先排序，避免“天气预报”被“天气”拆坏） */
    private static final String[] CITY_NOISE = {
            "天气预报", "天气情况", "帮我查一下", "帮我查询", "帮我看看", "帮我查下", "我想知道",
            "会不会下雨", "会不会有雨", "会不会下雪", "会不会", "适不适合", "请问一下", "查询一下",
            "查一下", "看一下", "告诉我", "想知道", "未来几天", "这几天的", "这几天", "多少度",
            "下不下雨", "下雨吗", "有雨吗", "下雪吗", "冷不冷", "热不热", "穿什么", "带伞", "紫外线",
            "空气质量", "湿度", "风力", "怎么样", "怎样", "如何", "预报", "情况", "今天", "明天",
            "后天", "大后天", "现在", "目前", "今晚", "早上", "上午", "中午", "下午", "晚上", "夜里",
            "最近", "本周", "这周", "周末", "天气", "气温", "温度", "下雨", "下雪", "台风", "请问",
            "帮我", "查询", "查下", "看看", "的", "那么", "那", "呢", "吗", "啊", "呀", "吧", "哦"
    };

    public Intent route(String question) {
        if (isWeather(question)) {
            return Intent.WEATHER;
        }
        if (needsWeb(question)) {
            return Intent.WEB;
        }
        return Intent.GENERAL;
    }

    public boolean isWeather(String q) {
        if (q == null) {
            return false;
        }
        for (String w : WEATHER_WORDS) {
            if (q.contains(w)) {
                return true;
            }
        }
        // 追问式天气：“那后天呢”“明天呢”“后天怎么样”→ 结合会话历史里的城市走天气工具，避免模型编造预报
        String compact = q.replaceAll("[\\s，。？！、,.?!呢]", "");
        if (compact.matches("^(那|那么)?(今天|明天|明日|后天|大后天)(会有雨|会下雨|下雨|天气)?(怎么样|如何)?$")) {
            return true;
        }
        return q.contains("冷") && q.endsWith("吗") && q.length() <= 8;
    }

    /** 天气问题里的日期偏移：0=今天/未说，1=明天，2=后天，3=大后天 */
    public int dayOffset(String q) {
        if (q == null) {
            return 0;
        }
        if (q.contains("大后天")) {
            return 3;
        }
        if (q.contains("后天")) {
            return 2;
        }
        if (q.contains("明天") || q.contains("明日")) {
            return 1;
        }
        return 0;
    }

    public boolean needsWeb(String q) {
        if (q == null) {
            return false;
        }
        String s = q.toLowerCase(Locale.ROOT);
        for (String w : WEB_TIME_WORDS) {
            if (s.contains(w)) {
                return true;
            }
        }
        for (String w : WEB_POLICY_WORDS) {
            if (s.contains(w)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从问题里猜城市名：剔除时间/问法/天气词后，剩下 2~6 个连续汉字即视为城市。
     * 例：“东莞今天天气怎么样” → “东莞”；“明天温度多少” → null（需追问城市）。
     */
    public String extractCity(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.replaceAll("[\\s，。？！、,.?!；;：:~～]", "");
        String[] noise = new String[CITY_NOISE.length];
        System.arraycopy(CITY_NOISE, 0, noise, 0, CITY_NOISE.length);
        // 先剔长词，再剔短词（CITY_NOISE 已大致按长到短排；保险起见按长度降序处理）
        java.util.Arrays.sort(noise, (a, b) -> Integer.compare(b.length(), a.length()));
        for (String w : noise) {
            s = s.replace(w, "");
        }
        String city = s.trim();
        if (city.length() >= 3 && city.endsWith("市")) {
            city = city.substring(0, city.length() - 1);
        }
        if (city.length() >= 2 && city.length() <= 6 && city.matches("^[\\u4e00-\\u9fa5]+$")) {
            return city;
        }
        return null;
    }
}
