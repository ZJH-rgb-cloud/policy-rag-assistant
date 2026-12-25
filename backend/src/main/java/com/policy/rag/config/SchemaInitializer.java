package com.policy.rag.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 启动时自动准备数据库结构（重复启动也安全，换电脑不用手动改表）：
 *  1) 登录用的 sys_user 表（CREATE TABLE IF NOT EXISTS）
 *  2) chat_record.session_id 列（2026-12-23 智能助手多轮对话；不存在才 ALTER）
 */
@Component
public class SchemaInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SchemaInitializer.class);

    private static final String CREATE_SYS_USER = """
            CREATE TABLE IF NOT EXISTS sys_user (
                id BIGINT NOT NULL AUTO_INCREMENT COMMENT '用户ID',
                username VARCHAR(50) NOT NULL COMMENT '登录名',
                password VARCHAR(255) NOT NULL COMMENT '密码哈希（PBKDF2，不存明文）',
                nickname VARCHAR(50) DEFAULT NULL COMMENT '昵称',
                create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '注册时间',
                PRIMARY KEY (id),
                UNIQUE KEY uk_username (username)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='系统用户表'
            """;

    private final DataSource dataSource;

    public SchemaInitializer(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void run(ApplicationArguments args) {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate(CREATE_SYS_USER);
            log.info("[初始化] sys_user 表已就绪（已存在则跳过）");
        } catch (Exception e) {
            log.error("[初始化] 创建 sys_user 表失败：{}", e.getMessage());
        }

        try (Connection conn = dataSource.getConnection()) {
            if (!columnExists(conn, "chat_record", "session_id")) {
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("ALTER TABLE chat_record ADD COLUMN session_id VARCHAR(64) NULL COMMENT '会话ID（智能助手多轮对话）'");
                    log.info("[初始化] chat_record 已新增 session_id 列");
                } catch (Exception e) {
                    log.error("[初始化] chat_record 新增 session_id 列失败：{}", e.getMessage());
                }
            } else {
                log.info("[初始化] chat_record.session_id 列已存在（跳过）");
            }
        } catch (Exception e) {
            log.error("[初始化] 检查 chat_record 结构失败：{}", e.getMessage());
        }
    }

    private boolean columnExists(Connection conn, String table, String column) throws Exception {
        String sql = "SELECT COUNT(*) FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }
}
