package com.lrj.platform.asynctask;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 仅在任务归属检查通过后创建；MVC 初始化完成前不查询历史，也不注册实时订阅。 */
record TaskStreamReplay(AsyncTaskSseService service, String taskId, String cursor, SseEmitter emitter) {

    /** 同一次请求只接管一次，避免异步完成后的再次分派重复回放。 */
    static final class Interceptor implements AsyncHandlerInterceptor {
        @Override
        public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response,
                                                   Object handler) {
            if (request.getAttribute(TaskStreamReplay.class.getName()) instanceof TaskStreamReplay replay) {
                request.removeAttribute(TaskStreamReplay.class.getName());
                replay.start();
            }
        }

        /** MVC 未能启动异步请求时没有容器完成回调，归还尚未接管的订阅名额。 */
        @Override
        public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                    Object handler, Exception ex) {
            if (request.getAttribute(TaskStreamReplay.class.getName()) instanceof TaskStreamReplay replay) {
                request.removeAttribute(TaskStreamReplay.class.getName());
                replay.emitter().complete();
            }
        }
    }

    private void start() {
        try {
            if (service.subscribe(taskId, cursor, emitter).isEmpty()) emitter.complete();
        } catch (java.io.IOException | RuntimeException failure) {
            emitter.completeWithError(failure);
        }
    }
}
