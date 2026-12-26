-- 初始化数据库与基础表（MySQL 8.0）
-- sys_user 表由后端启动时的 SchemaInitializer 自动创建，这里无需手工建。
CREATE DATABASE IF NOT EXISTS policy_rag DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE policy_rag;

CREATE TABLE IF NOT EXISTS doc_info (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '文档ID',
    doc_name VARCHAR(255) NOT NULL COMMENT '文档名称',
    upload_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '上传时间',
    status TINYINT NOT NULL DEFAULT 0 COMMENT '0未向量化，1已向量化',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '政策文档信息表';

CREATE TABLE IF NOT EXISTS chat_record (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '记录ID',
    question TEXT NOT NULL COMMENT '用户问题',
    answer MEDIUMTEXT COMMENT '模型回答',
    session_id VARCHAR(64) DEFAULT NULL COMMENT '会话ID（智能助手多轮对话归组，原问答记录为 NULL）',
    user_id BIGINT DEFAULT NULL COMMENT '所属用户ID（会话按用户隔离；历史数据可为 NULL，后端启动时自动补列）',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '提问时间',
    PRIMARY KEY (id),
    KEY idx_user_session (user_id, session_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '问答记录表';
