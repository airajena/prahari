package io.github.airajena.prahari.server.web;

import io.github.airajena.prahari.server.EngineHost;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Answers {@code 503 NOT_READY} to everything but health until recovery is done (05 §3.1). */
@Component
final class ReadyCheck implements HandlerInterceptor, WebMvcConfigurer {

    private final EngineHost host;

    ReadyCheck(EngineHost host) {
        this.host = host;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**").excludePathPatterns("/api/v1/health");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        host.engine();
        return true;
    }
}
