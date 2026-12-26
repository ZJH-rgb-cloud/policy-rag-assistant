package com.policy.rag.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 评测集（2026-12-26 评测重建）：
 * 从 classpath:eval/eval-dataset.json 读取，包含受控政策文档与题目。
 *
 * 题目分两类：
 *  - answerable=true ：可答题，用 expectedDocs 算 Recall@3、requiredFacts 关键要点组判正确；
 *  - answerable=false：库外应拒答题，只看系统是否拒答（不编造）。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class EvalDataset {

    private String id;
    private String name;
    private String version;
    private String description;
    private List<Document> documents = new ArrayList<>();
    private List<Question> questions = new ArrayList<>();

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Document {
        /** 文档唯一标识，检索命中时按它计算 Recall（写入 Qdrant payload.docKey） */
        private String key;
        private String name;
        private String content;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Question {
        private String id;
        /** 单点事实 / 多要点条件 / 库外应拒答 */
        private String category;
        private String question;
        private boolean answerable;
        /** 可答题应召回的文档 key 列表；应拒答题为空 */
        private List<String> expectedDocs = new ArrayList<>();
        /**
         * 关键要点组：每个元素是一组同义表达（用 | 分隔），答案命中任意一个即算命中该要点；
         * 全部要点都命中才判为答案正确。应拒答题为空。
         */
        private List<String> requiredFacts = new ArrayList<>();
        /** 参考答案，便于人工抽检与页面展示 */
        private String referenceAnswer;
    }

    /**
     * 加载后做一致性校验，避免评测集写错导致分数虚高或静默跳过。
     */
    public void validate() {
        if (documents == null || documents.isEmpty()) {
            throw new IllegalStateException("评测集缺少 documents");
        }
        if (questions == null || questions.isEmpty()) {
            throw new IllegalStateException("评测集缺少 questions");
        }
        Set<String> docKeys = new LinkedHashSet<>();
        for (Document d : documents) {
            if (isBlank(d.getKey()) || isBlank(d.getName()) || isBlank(d.getContent())) {
                throw new IllegalStateException("评测文档 key/name/content 不能为空");
            }
            if (!docKeys.add(d.getKey())) {
                throw new IllegalStateException("评测文档 key 重复: " + d.getKey());
            }
        }
        Set<String> ids = new LinkedHashSet<>();
        for (Question q : questions) {
            if (isBlank(q.getId()) || isBlank(q.getQuestion()) || isBlank(q.getCategory())) {
                throw new IllegalStateException("评测题目 id/category/question 不能为空");
            }
            if (!ids.add(q.getId())) {
                throw new IllegalStateException("评测题目 id 重复: " + q.getId());
            }
            if (q.isAnswerable()) {
                if (q.getExpectedDocs() == null || q.getExpectedDocs().isEmpty()) {
                    throw new IllegalStateException(q.getId() + " 可答题缺少 expectedDocs");
                }
                for (String key : q.getExpectedDocs()) {
                    if (!docKeys.contains(key)) {
                        throw new IllegalStateException(q.getId() + " 的 expectedDocs 引用了不存在的文档: " + key);
                    }
                }
                if (q.getRequiredFacts() == null || q.getRequiredFacts().isEmpty()) {
                    throw new IllegalStateException(q.getId() + " 可答题缺少 requiredFacts");
                }
            } else if ((q.getExpectedDocs() != null && !q.getExpectedDocs().isEmpty())
                    || (q.getRequiredFacts() != null && !q.getRequiredFacts().isEmpty())) {
                throw new IllegalStateException(q.getId() + " 应拒答题不应配置 expectedDocs / requiredFacts");
            }
        }
    }

    public int answerableCount() {
        int n = 0;
        for (Question q : questions) {
            if (q.isAnswerable()) n++;
        }
        return n;
    }

    public int unanswerableCount() {
        return questions.size() - answerableCount();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
