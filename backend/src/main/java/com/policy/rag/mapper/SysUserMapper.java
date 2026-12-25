package com.policy.rag.mapper;

import com.policy.rag.entity.SysUser;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 用户表 Mapper（注解写 SQL，与 DocInfoMapper 同一风格）
 */
@Mapper
public interface SysUserMapper {

    @Select("SELECT id, username, password, nickname, create_time FROM sys_user WHERE username = #{username}")
    SysUser selectByUsername(@Param("username") String username);

    @Select("SELECT id, username, nickname, create_time FROM sys_user WHERE id = #{id}")
    SysUser selectById(@Param("id") Long id);

    @Insert("INSERT INTO sys_user(username, password, nickname) VALUES(#{username}, #{password}, #{nickname})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SysUser user);
}
