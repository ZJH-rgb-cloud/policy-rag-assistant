package com.policy.rag.controller;

import com.policy.rag.common.Result;
import com.policy.rag.dto.AskResult;
import com.policy.rag.entity.ChatRecord;
import com.policy.rag.service.RagService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 问答接口
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private final RagService ragService;

    public ChatController(RagService ragService) {
        this.ragService = ragService;
    }

    /** 提问：返回基于政策文档的问答结果（含是否命中 Redis 缓存、耗时） */
    @PostMapping("/ask")
    public Result<AskResult> ask(@RequestAttribute("userId") Long userId,
                                @RequestBody Map<String, String> body) {
        return Result.success(ragService.ask(body.get("question"), null, userId));
    }

    /** 当前用户最近问答记录（2026-12-26 起按登录用户过滤，不再返回全站记录） */
    @GetMapping("/records")
    public Result<List<ChatRecord>> records(@RequestAttribute("userId") Long userId) {
        return Result.success(ragService.listChats(userId));
    }
}
