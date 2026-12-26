package com.policy.rag.controller;

import com.policy.rag.common.ForbiddenException;
import com.policy.rag.common.Result;
import com.policy.rag.dto.RagSearchResult;
import com.policy.rag.entity.SysUser;
import com.policy.rag.mapper.SysUserMapper;
import com.policy.rag.service.EvalService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * RAG A/B 评估模块入口（2026-12-26 评测重建 v2：40 题受控评测集 + 多轮重复 + runId 归档）。
 *
 * 鉴权：
 *  - /eval/** 全部需要登录（AuthInterceptor 拦截）；
 *  - 写操作 / 消耗额度操作（init、run、summary）仅 ADMIN；
 *  - /eval/init 会清空 A/B 向量库，还必须显式带 confirm=true（前端有二次确认）；
 *  - 只读：/eval/latest（最近结果）、/eval/history（归档列表）、/eval/history/{runId}（某次归档明细）、
 *          /eval/progress（当前跑批进度）、/eval/search（单题检索排查），登录即可。
 *
 * 标准流程：
 *   1) GET /eval/init?confirm=true      管理员：清空 A/B 两库并灌入 8 篇评测文档（同一份语料）
 *   2) GET /eval/run?rounds=3           管理员：跑 40 题 × A/B × rounds 轮（每轮冷启动 + 热缓存复测）
 *                                        → 导出 rag_eval_result.csv、归档 eval_history/&lt;runId&gt;.json/.csv
 *   3) GET /eval/latest                 已登录：只读最近一次结果（前端评测面板）
 *   4) GET /eval/history?limit=10       已登录：只读归档列表；/eval/history/{runId} 读取某次完整结果
 *   5) GET /eval/progress               已登录：只读进度快照（前端跑批时轮询显示第几轮/第几题）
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

    /** 初始化评测语料：清空两库并灌入同一份评测文档（仅管理员 + confirm=true） */
    @GetMapping("/init")
    public Result<Map<String, Object>> init(@RequestAttribute("userId") Long userId,
                                           @RequestParam(defaultValue = "false") boolean confirm) {
        requireAdmin(userId);
        if (!confirm) {
            return Result.fail(400, "危险操作已拦截：/eval/init 会清空 A/B 两个向量库、旧问答缓存，"
                    + "并只保留评测语料。确认后请带 confirm=true 再调用（前端会弹出二次确认）");
        }
        try {
            return Result.success(evalService.initTestData());
        } catch (Exception e) {
            return Result.fail(e.getMessage());
        }
    }

    /** 单独检索（line=a/b），只读排查召回片段与相似度分数，不生成答案（已登录即可） */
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
     * 完整跑批（仅管理员）：40 题 × A/B × rounds 轮（默认 3 轮，可选 1~5）
     * → 根目录 CSV（最后一轮）→ 归档 eval_history/&lt;runId&gt;.json/.csv → 覆盖 rag_eval_last.json。
     * 需先调用 /eval/init 灌入评测语料；本接口不会自动重置向量库（避免误清演示数据）。
     */
    @GetMapping("/run")
    public Result<Map<String, Object>> run(@RequestAttribute("userId") Long userId,
                                           @RequestParam(defaultValue = "3") int rounds) {
        requireAdmin(userId);
        if (rounds < EvalService.MIN_ROUNDS || rounds > EvalService.MAX_ROUNDS) {
            return Result.fail(400, "rounds 必须在 " + EvalService.MIN_ROUNDS + "~"
                    + EvalService.MAX_ROUNDS + " 之间，当前=" + rounds);
        }
        try {
            return Result.success(evalService.runEvaluation(rounds));
        } catch (Exception e) {
            return Result.fail("评估失败：" + e.getMessage());
        }
    }

    /**
     * 多轮重复评测但只返回汇总指标（仅管理员；和 /eval/run 一样消耗模型额度，
     * 但不导出 CSV、不写归档、不覆盖 latest）。
     */
    @GetMapping("/summary")
    public Result<Map<String, Object>> summary(@RequestAttribute("userId") Long userId,
                                               @RequestParam(defaultValue = "1") int rounds) {
        requireAdmin(userId);
        if (rounds < EvalService.MIN_ROUNDS || rounds > EvalService.MAX_ROUNDS) {
            return Result.fail(400, "rounds 必须在 " + EvalService.MIN_ROUNDS + "~"
                    + EvalService.MAX_ROUNDS + " 之间，当前=" + rounds);
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> summary = (Map<String, Object>) evalService.runRounds(rounds).get("summary");
            return Result.success(summary);
        } catch (Exception e) {
            return Result.fail(e.getMessage());
        }
    }

    /**
     * 最近一次评估结果（已登录即可，只读，无副作用）。
     * v3 返回 {formatVersion=3, runId, savedAt, rounds, durationMs, dataset, summary, aggregate, stability,
     *          records, roundRecords, csv, archive, archiveCsv, source}；
     * v2（单轮 40 题）仍可读；旧 6 题口径（formatVersion&lt;2）返回 legacy=true，由前端提示管理员重跑。
     */
    @GetMapping("/latest")
    public Result<Map<String, Object>> latest() {
        return Result.success(evalService.loadLastResult());
    }

    /**
     * 归档列表（已登录即可，只读）：按 runId 倒序返回摘要（不含逐题明细）。
     * 每项：{runId, savedAt, rounds, completedRounds, durationMs, summary, csv, archive}。
     */
    @GetMapping("/history")
    public Result<List<Map<String, Object>>> history(@RequestParam(defaultValue = "10") int limit) {
        return Result.success(evalService.listHistory(limit));
    }

    /** 某次归档的完整结果（已登录即可，只读）：runId 由 /eval/history 返回；不存在返回 404 */
    @GetMapping("/history/{runId}")
    public Result<Map<String, Object>> historyDetail(@PathVariable String runId) {
        Map<String, Object> data = evalService.loadHistory(runId);
        if (data == null) {
            return Result.fail(404, "未找到该次评估归档：" + runId);
        }
        return Result.success(data);
    }

    /** 当前/最近一次评测进度（已登录即可，只读）：前端跑批期间每 3 秒轮询显示进度 */
    @GetMapping("/progress")
    public Result<Map<String, Object>> progress() {
        return Result.success(evalService.progress());
    }

    /** 仅 ADMIN 角色可执行评测写操作；普通用户抛 ForbiddenException → 统一返回 code 403 */
    private void requireAdmin(Long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null || !"ADMIN".equalsIgnoreCase(user.getRole())) {
            throw new ForbiddenException("仅管理员可执行评测操作（初始化 / 批量评估）；当前账号为普通用户");
        }
    }
}
