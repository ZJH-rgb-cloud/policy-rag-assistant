package com.policy.rag.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 注册鉴权拦截器：决定哪些路径要登录、哪些不用。
 *
 * 需要登录：/api/**（文档管理、问答记录、/api/auth/me）、/rag/**（A/B 两线入库与问答）
 * 不用登录：/api/auth/login、/api/auth/register（登录注册本身）、/rag/b/health（服务探活）
 * 不在拦截范围内的：/eval/**（评估接口，浏览器地址栏直接打开演示，只读）、/test/**（连通性测试）
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final AuthInterceptor authInterceptor;

    public WebMvcConfig(AuthInterceptor authInterceptor) {
        this.authInterceptor = authInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/api/**", "/rag/**")
                .excludePathPatterns(
                        "/api/auth/login",
                        "/api/auth/register",
                        "/rag/b/health"
                );
    }
}
