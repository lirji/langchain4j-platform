package com.lrj.platform.conversation.memory.profile;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.UUID;

/** 一轮业务可以调用多次模型。创建独立关联号，保留真正的 W3C 跟踪上下文。 */
@Component
@ConditionalOnProperty(name = "app.workspace.ledger", havingValue = "true")
final class WorkspaceTraceFilter extends OncePerRequestFilter {
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || !request.getRequestURI().matches("/chat(/(stream|cascade|auto))?");
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                               FilterChain chain) throws ServletException, IOException {
        String trace = UUID.randomUUID().toString();
        response.setHeader("X-Workspace-Trace", trace);
        try (var ignored = MDC.putCloseable("workspaceTrace", trace)) {
            chain.doFilter(request, response);
        }
    }
}
