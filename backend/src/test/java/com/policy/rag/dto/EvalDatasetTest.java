package com.policy.rag.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * EvalDataset 单元测试：真实评测集加载校验 + 非法配置应快速失败（避免分数虚高）。
 */
class EvalDatasetTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void bundledDatasetIsValidAndHasExpectedShape() throws Exception {
        EvalDataset ds;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("eval/eval-dataset.json")) {
            assertNotNull(in, "classpath 下应有 eval/eval-dataset.json");
            ds = mapper.readValue(in, EvalDataset.class);
        }
        assertDoesNotThrow(ds::validate);

        assertEquals("policy-rag-eval-v1", ds.getId());
        assertEquals(8, ds.getDocuments().size());
        assertEquals(40, ds.getQuestions().size());
        assertEquals(32, ds.answerableCount());
        assertEquals(8, ds.unanswerableCount());

        long single = ds.getQuestions().stream().filter(q -> "单点事实".equals(q.getCategory())).count();
        long multi = ds.getQuestions().stream().filter(q -> "多要点条件".equals(q.getCategory())).count();
        long refusal = ds.getQuestions().stream().filter(q -> "库外应拒答".equals(q.getCategory())).count();
        assertEquals(25, single);
        assertEquals(7, multi);
        assertEquals(8, refusal);
        for (EvalDataset.Document doc : ds.getDocuments()) {
            assertTrue(doc.getContent().length() <= 300, "每篇评测文档应 ≤300 字以保证单切片: " + doc.getKey());
        }
    }

    @Test
    void duplicateDocumentKeyIsRejected() {
        EvalDataset ds = minimal();
        EvalDataset.Document dup = new EvalDataset.Document();
        dup.setKey("d1");
        dup.setName("重复文档");
        dup.setContent("内容");
        ds.getDocuments().add(dup);

        IllegalStateException ex = assertThrows(IllegalStateException.class, ds::validate);
        assertTrue(ex.getMessage().contains("key 重复"));
    }

    @Test
    void answerableQuestionReferencingMissingDocumentIsRejected() {
        EvalDataset ds = minimal();
        ds.getQuestions().get(0).setExpectedDocs(List.of("not-exist"));

        IllegalStateException ex = assertThrows(IllegalStateException.class, ds::validate);
        assertTrue(ex.getMessage().contains("不存在的文档"));
    }

    @Test
    void unanswerableQuestionWithExpectedDocsIsRejected() {
        EvalDataset ds = minimal();
        EvalDataset.Question q = ds.getQuestions().get(0);
        q.setAnswerable(false);
        // 应拒答题不得保留 expectedDocs / requiredFacts

        IllegalStateException ex = assertThrows(IllegalStateException.class, ds::validate);
        assertTrue(ex.getMessage().contains("应拒答题不应配置"));
    }

    private EvalDataset minimal() {
        EvalDataset ds = new EvalDataset();
        ds.setId("test");
        ds.setName("测试集");
        ds.setVersion("1.0");
        EvalDataset.Document d = new EvalDataset.Document();
        d.setKey("d1");
        d.setName("文档一");
        d.setContent("这是一篇测试文档。");
        ds.setDocuments(new java.util.ArrayList<>(List.of(d)));
        EvalDataset.Question q = new EvalDataset.Question();
        q.setId("Q01");
        q.setCategory("单点事实");
        q.setQuestion("测试问题");
        q.setAnswerable(true);
        q.setExpectedDocs(new java.util.ArrayList<>(List.of("d1")));
        q.setRequiredFacts(new java.util.ArrayList<>(List.of("答案")));
        ds.setQuestions(new java.util.ArrayList<>(List.of(q)));
        return ds;
    }
}
