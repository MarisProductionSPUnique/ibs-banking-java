package com.ibs;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.sql.SQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class DiagnosticEvents implements WebMvcConfigurer {
    private static final Logger LOG = LoggerFactory.getLogger(DiagnosticEvents.class);
    private static final String START = DiagnosticEvents.class.getName() + ".start";

    // Strict grammar for the student-facing snapshot. Never expose arbitrary log messages.
    static final java.util.regex.Pattern SAFE = java.util.regex.Pattern.compile(
        "event=(?:CONTROLLER_START|CONTROLLER_END|DB_START|DB_SUCCESS|DB_FAILURE) operation=[A-Za-z0-9_.$]{1,120}"
        + "(?: durationMs=[0-9]{1,15})?(?: status=[1-5][0-9]{2})?"
        + "(?: exception=[A-Za-z0-9_$]{1,100})?(?: SQLState=(?:[A-Z0-9]{5}|UNKNOWN) code=-?[0-9]{1,10})?"
    );

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            private String operation(Object handler) {
                if (!(handler instanceof HandlerMethod method)) return null;
                String name = method.getBeanType().getSimpleName() + "." + method.getMethod().getName();
                return name.matches("[A-Za-z0-9_.$]{1,120}") ? name : null;
            }
            @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                String op = operation(handler);
                if (op != null && MDC.get("requestId") != null) {
                    request.setAttribute(START, System.nanoTime());
                    LOG.info("event=CONTROLLER_START operation={}", op);
                }
                return true;
            }
            @Override public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
                String op = operation(handler);
                if (op == null || !(request.getAttribute(START) instanceof Long start) || MDC.get("requestId") == null) return;
                int status = ex != null && response.getStatus() < 400 ? 500 : response.getStatus();
                String message = "event=CONTROLLER_END operation={} durationMs={} status={}";
                if (status >= 500) LOG.error(message, op, elapsed(start), status);
                else if (status >= 400) LOG.warn(message, op, elapsed(start), status);
                else LOG.info(message, op, elapsed(start), status);
            }
        }).addPathPatterns("/api/**").excludePathPatterns("/api/support/**");
    }

    @FunctionalInterface interface SqlOperation<T> { T run() throws SQLException; }

    static <T> T jdbc(String operation, SqlOperation<T> work) throws SQLException {
        long start = System.nanoTime();
        boolean correlated = MDC.get("requestId") != null;
        if (correlated) LOG.info("event=DB_START operation={}", operation);
        try {
            T result = work.run();
            if (correlated) LOG.info("event=DB_SUCCESS operation={} durationMs={}", operation, elapsed(start));
            return result;
        } catch (SQLException error) {
            if (correlated) sqlFailure(operation, error, elapsed(start));
            throw error;
        }
    }

    static void sqlFailure(String operation, SQLException error, long duration) {
        if (MDC.get("requestId") == null) return;
        String state = error.getSQLState();
        if (state == null || !state.matches("[A-Z0-9]{5}")) state = "UNKNOWN";
        LOG.error("event=DB_FAILURE operation={} durationMs={} exception={} SQLState={} code={}",
                operation, duration, error.getClass().getSimpleName(), state, error.getErrorCode());
    }

    private static long elapsed(long start) { return (System.nanoTime() - start) / 1000000; }
}
