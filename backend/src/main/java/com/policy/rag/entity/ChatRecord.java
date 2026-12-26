package com.policy.rag.entity;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 问答记录表 chat_record
 */
@Data
public class ChatRecord {
    private Long id;
    /** 所属用户ID：会话查询/删除按此列隔离（2026-12-26 新增；历史记录可能为 NULL） */
    private Long userId;
    private String question;
    private String answer;
    /** 会话 ID：智能助手多轮对话归组用；原有问答记录此列为 NULL */
    private String sessionId;
    private LocalDateTime createTime;
}
