package com.policy.rag.controller;

import com.policy.rag.common.ForbiddenException;
import com.policy.rag.common.Result;
import com.policy.rag.dto.EvalRecord;
import com.policy.rag.dto.RagSearchResult;
import com.policy.rag.entity.SysUser;
import com.policy.rag.mapper.SysUserMapper;
import com.policy.rag.service.EvalService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * RAG A/B 评估模块入口（毕业论文对比实验用）。
 *
 * 鉴权（2026-12-26 起）：
 *  - /eval/** 全部需要登录（AuthInterceptor 拦截）；
 *  - 会重置向量库 / 消耗模型额度的操作（init、run、summary）仅 ADMIN 角色可用；
 *  - /eval/init 属于破坏性操作：除管理员外还必须显式带 confirm=true（前端会弹二次确认）。
 *
 * 使用顺序：
 *   1) GET /eval/init?confirm=true   管理员：清空 A/B 两库并灌入同一份测试文档
 *   2) GET /eval/run                 管理员：跑 6 题批量评估并导出 rag_eval_result.csv
 *   3) GET /eval/latest              已登录：查看最近一次结果（只读）
 */
@RestController
@RequestMapping("/eval")
public class EvalController {

    private final EvalService evalService;
    private final SysUserMapper userMapper;

    public EvalController(EvalService evalService, SysUserMapper userMapper) {
        this.evalService = evalService;
        this.userMapper = userMapper;
    }

    /** 初始化测试数据：清空两库并灌入同一份文档（仅管理员 + confirm=true） */
    @GetMapping("/init")
    public Result<Map<String, Object>> init(@RequestAttribute("userId") Long userId,
                                           @RequestParam(defaultValue = "false") boolean confirm) {
        requireAdmin(userId);
        if (!confirm) {
            return Result.fail(400, "危险操作已拦截：/eval/init 会清空 A/B 两个向量库并只保留测试文档。"
                    + "确认后请带 confirm=true 再调用（前端会弹出二次确认）");
        }
        try {
            return Result.success(evalService.initTestData());
        } catch (Exception e) {
            return Result.fail(e.getMessage());
        }
    }

    /** 单独检索（line=a/b），查看召回片段与相似度分数，不生成答案（已登录即可） */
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
     * 一键批量评估：跑 A/B 两条链路 → 导出 CSV → 返回明细与平均值（仅管理员）。
     */
    @GetMapping("/run")
    public Result<Map<String, Object>> run(@RequestAttribute("userId") Long userId) {
        requireAdmin(userId);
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
     * 最近一次评估结果（已登录即可，只读）。
     * 返回 {savedAt, summary, records, csv}；尚未跑过评估时 data 为 null。
     */
    @GetMapping("/latest")
    public Result<Map<String, Object>> latest() {
        return Result.success(evalService.loadLastResult());
    }

    /** 重新跑全量评估并返回平均指标（仅管理员；和 /eval/run 一样会消耗模型额度） */
    @GetMapping("/summary")
    public Result<Map<String, Object>> summary(@RequestAttribute("userId") Long userId) {
        requireAdmin(userId);
        try {
            return Result.success(evalService.summary(evalService.runBatchEval()));
        } catch (Exception e) {
            return Result.fail(e.getMessage());
        }
    }

    /** 仅 ADMIN 角色可执行评测写操作；普通用户抛 ForbiddenException → 统一返回 code 403 */
    private void requireAdmin(Long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null || !"ADMIN".equalsIgnoreCase(user.getRole())) {
            throw new ForbiddenException("仅管理员可执行评测操作（初始化 / 批量评估）；当前账号为普通用户");
        }
    }
}
