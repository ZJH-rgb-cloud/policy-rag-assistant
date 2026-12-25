package com.policy.rag;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScan(basePackages = "com.policy.rag.mapper")
public class PolicyRagBackendApplication {

    public static void main(String[] args) {
        SpringApplication.run(PolicyRagBackendApplication.class, args);
    }
}
