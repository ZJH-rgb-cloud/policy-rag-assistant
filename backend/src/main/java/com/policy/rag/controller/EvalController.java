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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG A/B 评估模块入口（2026-12-26 评测重建后口径：40 题受控评测集）。
 *
 * 鉴权：
 *  - /eval/** 全部需要登录（AuthInterceptor 拦截）；
 *  - 写操作 / 消耗额度操作（init、run、summary）仅 ADMIN；
 *  - /eval/init 会清空 A/B 向量库，还必须显式带 confirm=true（前端有二次确认）；
 *  - 只读：/eval/latest（最近结果）、/eval/search（单题检索排查），登录即可。
 *
 * 标准流程：
 *   1) GET /eval/init?confirm=true   管理员：清空 A/B 两库并灌入 8 篇评测文档（同一份语料）
 *   2) GET /eval/run                 管理员：跑 40 题 × A/B（冷启动指标 + 热缓存复测）→ 导出 CSV/JSON
 *   3) GET /eval/latest              已登录：只读最近一次结果（前端评测面板）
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
     * 批量评估（仅管理员）：40 题 × A/B 两线 → 导出 CSV → 保存 JSON → 返回明细与汇总指标。
     * 需先调用 /eval/init 灌入评测语料；本接口不会自动重置向量库（避免误清演示数据）。
     */
    @GetMapping("/run")
    public Result<Map<String, Object>> run(@RequestAttribute("userId") Long userId) {
        requireAdmin(userId);
        try {
            List<EvalRecord> records = evalService.runBatchEval();
            String csv = evalService.exportCsv(records);
            Map<String, Object> summary = evalService.summary(records);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("formatVersion", EvalService.FORMAT_VERSION);
            data.put("dataset", evalService.datasetInfo());
            data.put("csv", csv);
            data.put("summary", summary);
            data.put("records", records);
            evalService.saveLastResult(data); // 持久化最近一次结果，供 /eval/latest 只读读取
            return Result.success(data);
        } catch (Exception e) {
            return Result.fail("评估失败：" + e.getMessage());
        }
    }

    /**
     * 最近一次评估结果（已登录即可，只读，无副作用）。
     * 新口径返回 {formatVersion=2, savedAt, dataset, summary, records, csv, source}；
     * 尚未跑过或读到旧格式时返回 null / legacy=true（由前端提示管理员重跑）。
     */
    @GetMapping("/latest")
    public Result<Map<String, Object>> latest() {
        return Result.success(evalService.loadLastResult());
    }

    /** 重新跑全量评估并只返回汇总指标（仅管理员；和 /eval/run 一样消耗模型额度，不导出/不覆盖 latest） */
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
