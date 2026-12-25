package com.policy.rag.entity;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 系统用户表 sys_user
 * 注意：password 字段存的是加盐哈希（PBKDF2），永远不存明文密码
 */
@Data
public class SysUser {
    private Long id;
    private String username;
    /** 密码哈希，格式：pbkdf2_sha256$迭代次数$盐$哈希 */
    private String password;
    private String nickname;
    private LocalDateTime createTime;
}
