package com.policy.rag.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 智能助手聊天请求（2026-12-23 新增）
 * mode：local=仅本地 / auto=自动（默认）/ web=联网
 * 2026-12-23 B2：加 @NotBlank / @Size 校验，由 GlobalExceptionHandler 统一转成 {code:400,msg}
 */
@Data
public class AssistantRequest {
    @Size(max = 64, message = "会话 ID 过长")
    private String sessionId;

    @NotBlank(message = "问题不能为空")
    @Size(max = 800, message = "问题过长，请控制在 800 字以内")
    private String question;

    private String mode;
}
