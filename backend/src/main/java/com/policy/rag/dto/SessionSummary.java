package com.policy.rag.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 智能助手会话摘要（2026-12-23 新增，B3a 会话侧栏）：
 * 每个 session_id 一行，供前端左侧会话列表展示与切换。
 */
@Data
public class SessionSummary {
    private String sessionId;
    /** 该会话第一条用户问题（作标题） */
    private String title;
    /** 该会话问答轮数 */
    private Integer turns;
    /** 该会话最后一条记录时间 */
    private LocalDateTime lastTime;
}
