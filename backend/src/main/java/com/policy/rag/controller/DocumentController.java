package com.policy.rag.controller;

import com.policy.rag.common.Result;
import com.policy.rag.entity.DocInfo;
import com.policy.rag.service.RagService;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 文档管理接口
 */
@RestController
@RequestMapping("/api/document")
public class DocumentController {

    private final RagService ragService;

    public DocumentController(RagService ragService) {
        this.ragService = ragService;
    }

    /** 上传 PDF 并向量化入库 */
    @PostMapping("/upload")
    public Result<DocInfo> upload(@RequestParam("file") MultipartFile file) {
        return Result.success(ragService.upload(file));
    }

    /** 文档列表 */
    @GetMapping("/list")
    public Result<List<DocInfo>> list() {
        return Result.success(ragService.listDocs());
    }

    /** 删除文档（含向量） */
    @DeleteMapping("/{id}")
    public Result<String> delete(@PathVariable Long id) {
        ragService.deleteDoc(id);
        return Result.success("删除成功");
    }
}
