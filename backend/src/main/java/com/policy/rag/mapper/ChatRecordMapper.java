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
 */
@Mapper
public interface ChatRecordMapper {

    @Insert("INSERT INTO chat_record(question, answer, session_id) VALUES(#{question}, #{answer}, #{sessionId})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ChatRecord record);

    @Select("SELECT id, question, answer, session_id, create_time FROM chat_record ORDER BY id DESC LIMIT 100")
    List<ChatRecord> listRecent();

    /** 取某会话最近 limit 条记录（倒序，调用方自行反转成时间正序） */
    @Select("SELECT id, question, answer, session_id, create_time FROM chat_record "
            + "WHERE session_id = #{sessionId} ORDER BY id DESC LIMIT #{limit}")
    List<ChatRecord> listBySession(@Param("sessionId") String sessionId, @Param("limit") int limit);

    /** 会话列表：每个 session_id 一行，标题取该会话第一条用户问题，按最后活跃倒序 */
    @Select("SELECT c.session_id, "
            + "(SELECT question FROM chat_record WHERE session_id = c.session_id ORDER BY id ASC LIMIT 1) AS title, "
            + "COUNT(*) AS turns, MAX(c.create_time) AS last_time "
            + "FROM chat_record c WHERE c.session_id IS NOT NULL "
            + "GROUP BY c.session_id ORDER BY MAX(c.id) DESC LIMIT #{limit}")
    List<SessionSummary> listSessions(@Param("limit") int limit);

    /** 删除某个会话的全部问答记录 */
    @Delete("DELETE FROM chat_record WHERE session_id = #{sessionId}")
    int deleteBySession(@Param("sessionId") String sessionId);
}
