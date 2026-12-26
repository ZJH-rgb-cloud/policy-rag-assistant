package com.policy.rag.controller;

import com.policy.rag.common.Result;
import com.policy.rag.dto.AssistantReply;
import com.policy.rag.dto.AssistantRequest;
import com.policy.rag.dto.SessionSummary;
import com.policy.rag.entity.ChatRecord;
import com.policy.rag.service.AssistantService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能助手接口（2026-12-23 新增）。路径在 /api/** 下，自动受现有 JWT 登录拦截保护。
 * 2026-12-26：所有会话操作按当前登录用户隔离（userId 来自拦截器解析的 token，不接受前端传入）。
 *
 *  POST   /api/assistant/chat             {sessionId, question, mode: local|auto|web}
 *  GET    /api/assistant/history          ?sessionId=xxx      当前用户某会话记录（时间正序，最多 50 条）
 *  GET    /api/assistant/sessions         ?limit=20           当前用户的会话摘要列表
 *  DELETE /api/assistant/sessions/{id}                        删除当前用户某会话全部记录
 */
@RestController
@RequestMapping("/api/assistant")
public class AssistantController {

    private final AssistantService assistantService;

    public AssistantController(AssistantService assistantService) {
        this.assistantService = assistantService;
    }

    /** 参数校验与异常统一由 GlobalExceptionHandler 转成 Result（B2 起不再 try/catch 吞掉） */
    @PostMapping("/chat")
    public Result<AssistantReply> chat(@RequestAttribute("userId") Long userId,
                                       @Valid @RequestBody AssistantRequest request) {
        return Result.success(assistantService.ask(request, userId));
    }

    @GetMapping("/history")
    public Result<List<ChatRecord>> history(@RequestAttribute("userId") Long userId,
                                            @RequestParam(required = false) String sessionId) {
        return Result.success(assistantService.history(sessionId, userId));
    }

    @GetMapping("/sessions")
    public Result<List<SessionSummary>> sessions(@RequestAttribute("userId") Long userId,
                                                 @RequestParam(defaultValue = "20") int limit) {
        return Result.success(assistantService.sessions(limit, userId));
    }

    @DeleteMapping("/sessions/{sessionId}")
    public Result<Map<String, Object>> deleteSession(@RequestAttribute("userId") Long userId,
                                                     @PathVariable String sessionId) {
        int deleted = assistantService.deleteSession(sessionId, userId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessionId", sessionId);
        data.put("deleted", deleted);
        return Result.success(data);
    }
}
