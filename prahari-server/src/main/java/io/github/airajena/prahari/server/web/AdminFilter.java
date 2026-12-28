package io.github.airajena.prahari.server.web;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * The first thing every HTTP request meets. Gives it a trace ID and refuses it without a valid API key
 * (FR-47). Only the exact paths in {@link #OPEN} need no key; everything else does, including paths
 * that do not exist, so a new endpoint can never be open by accident.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
final class AdminFilter extends OncePerRequestFilter {

    static final String TRACE_ID = "traceId";
    static final String KEY_HEADER = "X-Api-Key";
    static final Set<String> OPEN = Set.of("/api/v1/health", "/actuator/prometheus");

    private static final Logger LOG = LoggerFactory.getLogger(AdminFilter.class);
    private static final long WARN_EVERY_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final ApiKeys keys;
    private final JsonMapper json;
    private final Counter failures;
    private final AtomicLong lastWarning = new AtomicLong(System.nanoTime() - WARN_EVERY_NANOS);

    AdminFilter(ApiKeys keys, JsonMapper json, MeterRegistry metrics) {
        this.keys = keys;
        this.json = json;
        this.failures = metrics.counter("prahari.admin.auth.failures");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        MDC.put(TRACE_ID, HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextLong()));
        try {
            if (!OPEN.contains(request.getRequestURI())) {
                String name = keys.nameOf(request.getHeader(KEY_HEADER));
                if (name == null) {
                    refuse(request, response);
                    return;
                }
                request.setAttribute(Caller.ATTRIBUTE, new Caller(name, request.getRemoteAddr()));
            }
            chain.doFilter(request, response);
        } finally {
            MDC.remove(TRACE_ID);
        }
    }

    private void refuse(HttpServletRequest request, HttpServletResponse response) throws IOException {
        failures.increment();
        long last = lastWarning.get();
        long now = System.nanoTime();
        if (now - last >= WARN_EVERY_NANOS && lastWarning.compareAndSet(last, now)) {
            LOG.warn("admin_auth_failed: missing or wrong API key from {} ({} so far)", request.getRemoteAddr(), (long)
                    failures.count());
        }
        response.setStatus(ErrorCode.UNAUTHORIZED.status());
        response.setContentType("application/json");
        byte[] body = json.writeValueAsBytes(
                ErrorAnswer.of(ErrorCode.UNAUTHORIZED, "A valid " + KEY_HEADER + " header is required.", List.of()));
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }
}
