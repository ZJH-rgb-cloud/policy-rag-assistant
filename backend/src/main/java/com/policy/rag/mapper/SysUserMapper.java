package com.policy.rag.mapper;

import com.policy.rag.entity.SysUser;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 用户表 Mapper（注解写 SQL，与 DocInfoMapper 同一风格）
 * 2026-12-26：新增 role 列（USER / ADMIN），登录与 /me 均返回；首注册用户自动成为 ADMIN
 */
@Mapper
public interface SysUserMapper {

    @Select("SELECT id, username, password, nickname, role, create_time FROM sys_user WHERE username = #{username}")
    SysUser selectByUsername(@Param("username") String username);

    @Select("SELECT id, username, nickname, role, create_time FROM sys_user WHERE id = #{id}")
    SysUser selectById(@Param("id") Long id);

    /** 用户总数：用于判断注册的是不是第一个用户（第一个自动成为管理员） */
    @Select("SELECT COUNT(*) FROM sys_user")
    int countAll();

    @Insert("INSERT INTO sys_user(username, password, nickname, role) VALUES(#{username}, #{password}, #{nickname}, #{role})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SysUser user);
}
