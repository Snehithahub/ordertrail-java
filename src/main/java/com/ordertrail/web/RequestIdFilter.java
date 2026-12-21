package com.ordertrail.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/** Takes X-Request-Id from the load balancer or caller (or makes one), puts it in every log line and the response. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger("ordertrail.access");
    private static final Pattern SAFE = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String rid = req.getHeader("X-Request-Id");
        if (rid == null || !SAFE.matcher(rid).matches()) {   // no log injection through the header
            rid = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        long t0 = System.nanoTime();
        MDC.put("rid", rid);
        res.setHeader("X-Request-Id", rid);
        try {
            chain.doFilter(req, res);
        } finally {
            log.info("{} {} {} {}ms", req.getMethod(), req.getRequestURI(), res.getStatus(),
                    String.format("%.1f", (System.nanoTime() - t0) / 1e6));
            MDC.remove("rid");
        }
    }
}
