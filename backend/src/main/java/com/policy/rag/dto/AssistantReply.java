package com.policy.rag.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 智能助手回复（2026-12-23 新增）
 *
 * route 取值：
 *  - local   引用本地政策库原文片段作答（RAG）
 *  - weather 调用免费天气接口（Open-Meteo / wttr.in）
 *  - web     阿里云百炼联网搜索整理，附来源链接
 *  - model   大模型自身知识直答，未引用本地库
 */
@Data
public class AssistantReply {
    private String answer;
    private String sessionId;
    private String mode;
    /** local / weather / web / model */
    private String route;
    /** 展示用来源标签，如“本地政策库”“模型通用知识” */
    private String routeLabel;
    private boolean cacheHit;
    private long costMs;
    /** 是否发生降级（例如联网失败退回模型直答） */
    private boolean degraded = false;
    /** 来源说明 / 风险提示（前端在答案下方灰字展示） */
    private String notice;
    /** 本地检索到的片段 */
    private List<SourceItem> sources = new ArrayList<>();
    /** 联网搜索来源链接 */
    private List<LinkItem> links = new ArrayList<>();

    @Data
    public static class SourceItem {
        private String title;
        private String snippet;
        private Double score;

        public SourceItem() {
        }

        public SourceItem(String title, String snippet, Double score) {
            this.title = title;
            this.snippet = snippet;
            this.score = score;
        }
    }

    @Data
    public static class LinkItem {
        private String title;
        private String url;
        private String site;

        public LinkItem() {
        }

        public LinkItem(String title, String url, String site) {
            this.title = title;
            this.url = url;
            this.site = site;
        }
    }
}
