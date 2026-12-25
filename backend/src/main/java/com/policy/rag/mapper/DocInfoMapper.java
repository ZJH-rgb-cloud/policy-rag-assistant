package com.policy.rag.mapper;

import com.policy.rag.entity.DocInfo;
import org.apache.ibatis.annotations.*;

import java.util.List;

/**
 * 文档表 Mapper（用注解写 SQL，无需 XML）
 */
@Mapper
public interface DocInfoMapper {

    @Insert("INSERT INTO doc_info(doc_name, status) VALUES(#{docName}, #{status})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(DocInfo docInfo);

    @Select("SELECT id, doc_name, upload_time, status FROM doc_info ORDER BY id DESC")
    List<DocInfo> listAll();

    @Update("UPDATE doc_info SET status = #{status} WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") Integer status);

    @Delete("DELETE FROM doc_info WHERE id = #{id}")
    int deleteById(@Param("id") Long id);
}
