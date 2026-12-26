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
 *  1) 登录用的 sys_user 表 + role 列（USER 普通用户 / ADMIN 管理员）
 *  2) chat_record.session_id 列（2026-12-23 智能助手多轮对话）
 *  3) chat_record.user_id 列 + (user_id, session_id) 联合索引（2026-12-26 会话按登录用户隔离）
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
                role VARCHAR(20) NOT NULL DEFAULT 'USER' COMMENT '角色：USER普通用户 / ADMIN管理员',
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
        try (Connection conn = dataSource.getConnection()) {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(CREATE_SYS_USER);
                log.info("[初始化] sys_user 表已就绪（已存在则跳过）");
            } catch (Exception e) {
                log.error("[初始化] 创建 sys_user 表失败：{}", e.getMessage());
            }

            ensureColumn(conn, "sys_user", "role",
                    "ALTER TABLE sys_user ADD COLUMN role VARCHAR(20) NOT NULL DEFAULT 'USER' "
                            + "COMMENT '角色：USER普通用户 / ADMIN管理员'");

            ensureColumn(conn, "chat_record", "session_id",
                    "ALTER TABLE chat_record ADD COLUMN session_id VARCHAR(64) NULL "
                            + "COMMENT '会话ID（智能助手多轮对话）'");

            ensureColumn(conn, "chat_record", "user_id",
                    "ALTER TABLE chat_record ADD COLUMN user_id BIGINT NULL "
                            + "COMMENT '所属用户ID（会话按用户隔离；历史数据为空表示未归属）'");

            ensureIndex(conn, "chat_record", "idx_user_session",
                    "CREATE INDEX idx_user_session ON chat_record(user_id, session_id)");
        } catch (Exception e) {
            log.error("[初始化] 检查数据库结构失败：{}", e.getMessage());
        }
    }

    /** 列不存在才 ALTER，存在直接跳过 */
    private void ensureColumn(Connection conn, String table, String column, String ddl) {
        try {
            if (columnExists(conn, table, column)) {
                log.info("[初始化] {}.{} 列已存在（跳过）", table, column);
                return;
            }
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(ddl);
            }
            log.info("[初始化] {} 已新增 {} 列", table, column);
        } catch (Exception e) {
            log.error("[初始化] {}.{} 列初始化失败：{}", table, column, e.getMessage());
        }
    }

    /** 索引不存在才 CREATE，存在直接跳过 */
    private void ensureIndex(Connection conn, String table, String index, String ddl) {
        try {
            if (indexExists(conn, table, index)) {
                log.info("[初始化] {} 索引 {} 已存在（跳过）", table, index);
                return;
            }
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(ddl);
            }
            log.info("[初始化] {} 已新增索引 {}", table, index);
        } catch (Exception e) {
            log.error("[初始化] {} 索引 {} 创建失败：{}", table, index, e.getMessage());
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

    private boolean indexExists(Connection conn, String table, String index) throws Exception {
        String sql = "SELECT COUNT(*) FROM information_schema.STATISTICS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, table);
            ps.setString(2, index);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }
}
