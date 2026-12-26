package com.policy.rag.mapper;

import com.policy.rag.dto.SessionSummary;
import com.policy.rag.entity.ChatRecord;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 问答记录表 Mapper
 * 2026-12-23：新增 session_id 列（智能助手多轮对话归组），原有记录仍可为 NULL
 * 2026-12-23 B3a：新增会话摘要列表查询、按会话删除
 * 2026-12-26：新增 user_id 列，会话查询 / 删除 / 历史一律按登录用户隔离（不再共享全局会话）
 */
@Mapper
public interface ChatRecordMapper {

    @Insert("INSERT INTO chat_record(user_id, question, answer, session_id) "
            + "VALUES(#{userId}, #{question}, #{answer}, #{sessionId})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ChatRecord record);

    /** 某用户最近 100 条问答记录（/api/chat/records） */
    @Select("SELECT id, user_id, question, answer, session_id, create_time FROM chat_record "
            + "WHERE user_id = #{userId} ORDER BY id DESC LIMIT 100")
    List<ChatRecord> listRecent(@Param("userId") Long userId);

    /** 取某用户某会话最近 limit 条记录（倒序，调用方自行反转成时间正序） */
    @Select("SELECT id, user_id, question, answer, session_id, create_time FROM chat_record "
            + "WHERE user_id = #{userId} AND session_id = #{sessionId} ORDER BY id DESC LIMIT #{limit}")
    List<ChatRecord> listBySession(@Param("userId") Long userId,
                                   @Param("sessionId") String sessionId,
                                   @Param("limit") int limit);

    /** 某用户的会话列表：每个 session_id 一行，标题取该会话第一条问题，按最后活跃倒序 */
    @Select("SELECT c.session_id, "
            + "(SELECT question FROM chat_record WHERE user_id = c.user_id AND session_id = c.session_id "
            + "ORDER BY id ASC LIMIT 1) AS title, "
            + "COUNT(*) AS turns, MAX(c.create_time) AS last_time "
            + "FROM chat_record c WHERE c.session_id IS NOT NULL AND c.user_id = #{userId} "
            + "GROUP BY c.user_id, c.session_id ORDER BY MAX(c.id) DESC LIMIT #{limit}")
    List<SessionSummary> listSessions(@Param("userId") Long userId, @Param("limit") int limit);

    /** 删除某用户某会话的全部问答记录（不会删到其他用户的同名会话） */
    @Delete("DELETE FROM chat_record WHERE user_id = #{userId} AND session_id = #{sessionId}")
    int deleteBySession(@Param("userId") Long userId, @Param("sessionId") String sessionId);
}
