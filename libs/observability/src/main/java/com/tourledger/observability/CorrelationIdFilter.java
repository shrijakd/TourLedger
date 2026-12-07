package com.tourledger.observability;

import io.micrometer.common.KeyValue;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.filter.ServerHttpObservationFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Servlet side of the correlation id (ADR-0016 point 5, ADR-0019). The gateway assigns {@code X-Correlation-Id};
 * this filter puts it in the MDC (every log line of the request), on the HTTP server span as
 * {@code correlation.id} (find the trace in Tempo from the id a customer quotes), and back on the response.
 * A call that did not come through the gateway gets a fresh id. The value is checked like at the gateway, so a
 * client cannot inject log lines or huge strings.
 *
 * <p>Runs right after Boot's {@link ServerHttpObservationFilter}, whose observation it tags.
 */
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Correlation-Id";
    public static final String MDC_KEY = "correlationId";
    public static final String SPAN_TAG = "correlation.id";
    private static final Pattern SANE = Pattern.compile("[A-Za-z0-9._:-]{8,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String supplied = request.getHeader(HEADER);
        String id = supplied != null && SANE.matcher(supplied).matches() ? supplied : UUID.randomUUID().toString();
        ServerHttpObservationFilter.findObservationContext(request)
                .ifPresent(context -> context.addHighCardinalityKeyValue(KeyValue.of(SPAN_TAG, id)));
        response.setHeader(HEADER, id);
        MDC.put(MDC_KEY, id);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }
}
