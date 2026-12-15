package com.cebp.fleet.common;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Optional shared operator key (decision C). Off unless fleet.operator-api-key (env FLEET_OPERATOR_API_KEY) is set.
 * When on, these need the X-Operator-Key header:
 * POST /vehicles, PATCH /vehicles/{vehicleId}, POST /vehicles/{vehicleId}/maintenance, PATCH /maintenance/{id},
 * and GET /rentals without a riderId filter. Everything else stays open.
 *
 * <p>Limits, on purpose: one shared key, no operator identity, plain HTTP outside a TLS proxy, and no rider
 * ownership check. The key is never logged. It is compared in constant time, on SHA-256 digests so the length of
 * the key does not leak either.
 */
@Component
public class OperatorKeyInterceptor implements HandlerInterceptor {
    static final String HEADER = "X-Operator-Key";

    /** Digest of the configured key, or null when the check is off. */
    private final byte[] expectedDigest;

    public OperatorKeyInterceptor(@Value("${fleet.operator-api-key:}") String configuredKey) {
        this.expectedDigest = configuredKey == null || configuredKey.isBlank() ? null : digest(configuredKey);
    }

    boolean enabled() {
        return expectedDigest != null;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!enabled() || !requiresKey(request)) return true;
        String given = request.getHeader(HEADER);
        if (given == null || !MessageDigest.isEqual(digest(given), expectedDigest)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED,
                    "A valid " + HEADER + " header is required for this operation.");
        }
        return true;
    }

    /** Decided by the matched route pattern and method, so the context path and path variables do not matter. */
    static boolean requiresKey(HttpServletRequest request) {
        Object matched = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (!(matched instanceof String pattern)) return false;
        String method = request.getMethod();
        if ("POST".equals(method) && "/vehicles".equals(pattern)) return true;
        if ("PATCH".equals(method) && "/vehicles/{vehicleId}".equals(pattern)) return true;
        if ("POST".equals(method) && "/vehicles/{vehicleId}/maintenance".equals(pattern)) return true;
        if ("PATCH".equals(method) && "/maintenance/{id}".equals(pattern)) return true;
        String riderId = request.getParameter("riderId");
        return "GET".equals(method) && "/rentals".equals(pattern) && (riderId == null || riderId.isBlank());
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
