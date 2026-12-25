package com.policy.rag.controller;

import com.policy.rag.common.Result;
import com.policy.rag.dto.EvalRecord;
import com.policy.rag.dto.RagSearchResult;
import com.policy.rag.service.EvalService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * RAG A/B 评估模块入口（毕业论文对比实验用）。
 *
 * 使用顺序：
 *   1) GET /eval/init   初始化：两库灌入相同测试文档（保证公平）
 *   2) GET /eval/run    跑批量评估并导出 rag_eval_result.csv
 *   3) GET /eval/summary 查看平均值（可再次调用，不重跑）
 */
@RestController
@RequestMapping("/eval")
public class EvalController {

    private final EvalService evalService;

    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    /** 初始化测试数据：清空两库并灌入同一份文档 */
    @GetMapping("/init")
    public Result<Map<String, Object>> init() {
        try {
            return Result.success(evalService.initTestData());
        } catch (Exception e) {
            return Result.fail(e.getMessage());
        }
    }

    /** 单独检索（line=a/b），查看召回片段与相似度分数，不生成答案 */
    @GetMapping("/search")
    public Result<RagSearchResult> search(@RequestParam String question,
                                          @RequestParam(defaultValue = "a") String line) {
        try {
            return Result.success(evalService.searchOnly(question, "b".equalsIgnoreCase(line)));
        } catch (Exception e) {
            return Result.fail(e.getMessage());
        }
    }

    /**
     * 一键批量评估：跑 A/B 两条链路 → 导出 CSV → 返回明细与平均值。
     */
    @GetMapping("/run")
    public Result<Map<String, Object>> run() {
        try {
            List<EvalRecord> records = evalService.runBatchEval();
            String csv = evalService.exportCsv(records);
            Map<String, Object> avg = evalService.summary(records);
            Map<String, Object> data = new java.util.HashMap<>();
            data.put("csv", csv);
            data.put("summary", avg);
            data.put("records", records);
            evalService.saveLastResult(data); // 持久化最近一次结果，供 /eval/latest 直接读取
            return Result.success(data);
        } catch (Exception e) {
            return Result.fail("评估失败：" + e.getMessage());
        }
    }

    /**
     * 最近一次评估结果（前端“评测可视化”面板打开时直接读取，不重跑评估）。
     * 返回 {savedAt, summary, records, csv}；尚未跑过评估时 data 为 null。
     */
    @GetMapping("/latest")
    public Result<Map<String, Object>> latest() {
        return Result.success(evalService.loadLastResult());
    }

    /** 仅返回平均指标，便于快速查看 */
    @GetMapping("/summary")
    public Result<Map<String, Object>> summary() {
        try {
            return Result.success(evalService.summary(evalService.runBatchEval()));
        } catch (Exception e) {
            return Result.fail(e.getMessage());
        }
    }
}
