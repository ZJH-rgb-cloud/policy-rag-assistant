package com.policy.rag.entity;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 问答记录表 chat_record
 */
@Data
public class ChatRecord {
    private Long id;
    private String question;
    private String answer;
    /** 会话 ID：智能助手多轮对话归组用；原有问答记录此列为 NULL */
    private String sessionId;
    private LocalDateTime createTime;
}
