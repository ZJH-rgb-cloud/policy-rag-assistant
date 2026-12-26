package com.policy.rag.service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 评测判分工具（纯函数，便于单元测试与人工复核）。
 *
 * 设计取舍：不调用 LLM 当裁判，改用「可解释的规则判分」——
 *  - 答案正确率 = 关键要点组全部命中，且没有被判为拒答；
 *  - 拒答率     = 应拒答题中触发拒答话术的比例；
 *  - Recall@3   = 期望文档 key 出现在检索 top3 文档中的比例。
 * 规则判分有边界（换述可能漏判），因此 CSV 保留 aScore / bScore 供人工抽检复核。
 */
public final class EvalScorer {

    /**
     * 拒答判定正则（作用在归一化文本上）：
     * 只要答案在说「资料里没有 / 未给出 / 未明确 / 数据未更新」等，就视为没有硬答。
     * 允许少量常见修饰词（直接、明确、具体…），但不做任意长间隔匹配，避免把
     * 「未在规定时间内提供材料」这类正常业务表述误判为拒答。
     * 像「通常是…」「应该是…」这类猜测不是拒答（它们是在编造，不是承认不知道）。
     *
     * 2026-12-26 多轮归档回测：B 线部分库外题会用「无法提供 / 无法获取」作答（属于明确拒答），
     * 初版漏判；补充「提供|获取|查到|找到」以及「数据/信息…没有更新/公布」两类常见拒答话术后，
     * 对 3 轮 × 40 题 × 2 线共 240 条答案回测，可答题 0 误判、库外题识别更准确。
     */
    private static final List<Pattern> REFUSAL_PATTERNS = List.of(
            Pattern.compile("(无法|不能|没法|没有办法)(回答|确定|判断|给出|查询|获知|提供|获取|查到|找到)"),
            Pattern.compile("(没有|并未|未)(直接|明确|具体|详细|相关|任何)?(提到|提及|说明|提供|规定|包含|涉及|披露|明确|列出|给出|公布|发布|出台|体现)"),
            Pattern.compile("(没有|并未|未)(在|于)(提供的|所给|当前|现有|上述)?(政策|资料|文件|内容|文本|上下文).{0,12}(提到|提及|说明|提供|规定|包含|涉及|披露|明确|列出|给出|公布|发布|出台|体现)"),
            Pattern.compile("(没有|无)(相关|任何|这类|该)?(信息|内容|数据|记录|资料)"),
            Pattern.compile("(信息|数据|内容|标准|政策|情况).{0,6}(没有|未)(更新|公布|发布|明确|给出)"),
            Pattern.compile("查不到|不得编造")
    );

    private EvalScorer() {
    }

    /**
     * 文本归一化：全半角统一（NFKC）+ 小写 + 去掉空白与常见分隔标点，
     * 使 "50,000 元"、"50，000元" 都能命中 "50000"。
     */
    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return s.replaceAll("[\\s,，。;；:：'\"“”‘’*`]+", "");
    }

    /** 答案是否拒答；空答案不算拒答（属于异常/无输出） */
    public static boolean isRefused(String answer) {
        if (answer == null || answer.isBlank()) {
            return false;
        }
        String normalized = normalize(answer);
        for (Pattern pattern : REFUSAL_PATTERNS) {
            if (pattern.matcher(normalized).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 关键要点覆盖率：requiredFactGroups 每个元素是一组同义表达（用 | 分隔），
     * 命中组内任一表达即算该要点命中。
     *
     * @return 0.0 ~ 1.0；要点组为空时返回 0.0（由评测集校验保证可答题不会为空）
     */
    public static double factCoverage(String answer, List<String> requiredFactGroups) {
        if (requiredFactGroups == null || requiredFactGroups.isEmpty()) {
            return 0.0;
        }
        String normalized = normalize(answer);
        int matched = 0;
        for (String group : requiredFactGroups) {
            if (group == null || group.isBlank()) {
                continue;
            }
            for (String alternative : group.split("\\|")) {
                String alt = normalize(alternative);
                if (!alt.isEmpty() && normalized.contains(alt)) {
                    matched++;
                    break;
                }
            }
        }
        return (double) matched / requiredFactGroups.size();
    }

    /**
     * Recall@3：期望文档命中的比例。没有期望文档（应拒答题）返回 null。
     * 只看检索返回的前 3 个文档 key，忽略与本题无关的额外命中。
     */
    public static Double recallAt3(List<String> retrievedDocKeys, List<String> expectedDocs) {
        if (expectedDocs == null || expectedDocs.isEmpty()) {
            return null;
        }
        Set<String> top3 = new LinkedHashSet<>();
        if (retrievedDocKeys != null) {
            // 严格只取前 3 个命中位置；重复命中的同一文档不会让第 4 个位置递补进来
            int slots = 0;
            for (String key : retrievedDocKeys) {
                if (slots >= 3) break;
                slots++;
                if (key != null && !key.isBlank()) {
                    top3.add(key);
                }
            }
        }
        int hit = 0;
        for (String expected : new LinkedHashSet<>(expectedDocs)) {
            if (top3.contains(expected)) {
                hit++;
            }
        }
        return (double) hit / new LinkedHashSet<>(expectedDocs).size();
    }

    /**
     * 最近秩百分位（nearest-rank）：P95 表示 95% 的样本不超过该值。
     * 样本为空返回 null。
     */
    public static Long percentile(List<Long> samples, double percentile) {
        if (samples == null || samples.isEmpty()) {
            return null;
        }
        List<Long> sorted = new ArrayList<>(samples);
        Collections.sort(sorted);
        int n = sorted.size();
        int rank = (int) Math.ceil(percentile * n) - 1;
        int index = Math.max(0, Math.min(n - 1, rank));
        return sorted.get(index);
    }

    /** 四舍五入到 4 位小数，避免 JSON 里出现 0.8750000000000001 这类噪声 */
    public static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }
}
