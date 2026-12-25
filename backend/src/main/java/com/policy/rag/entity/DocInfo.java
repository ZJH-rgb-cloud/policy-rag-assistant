package com.policy.rag.entity;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 政策文档信息表 doc_info
 */
@Data
public class DocInfo {
    private Long id;
    private String docName;
    private LocalDateTime uploadTime;
    /** 0未向量化，1已向量化 */
    private Integer status;
}
