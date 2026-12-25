package com.policy.rag.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 问答请求（线路 B）
 * 2026-12-23 B2：加 @NotBlank 校验
 */
@Data
public class ChatRequest {
    /** 用户问题 */
    @NotBlank(message = "问题不能为空")
    private String question;
}
