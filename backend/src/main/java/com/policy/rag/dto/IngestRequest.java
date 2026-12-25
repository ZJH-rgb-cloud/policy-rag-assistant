package com.policy.rag.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 文档入库请求（线路 B）
 * 2026-12-23 B2：加 @NotBlank 校验
 */
@Data
public class IngestRequest {
    /** 政策文档纯文本 */
    @NotBlank(message = "政策文本不能为空")
    private String text;
    /** 切片字数，可选，默认 300 */
    private int chunkSize = 300;
}
