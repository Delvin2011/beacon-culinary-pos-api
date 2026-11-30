package com.optimumscs.pos.portal;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * T3-1: the operator session's limits, in the portal's security chain only (not a bean, so not a servlet filter):
 * idle (no request for app.portal.session.idle-timeout) and maximum (app.portal.session.max-age since sign-in). Past
 * either, the session ends and the request is answered 401; otherwise its last-seen time moves on. The app's Clock.
 */
final class PortalSessionLimits extends OncePerRequestFilter {
    private final Duration idle;
    private final Duration maximum;
    private final Clock clock;

    PortalSessionLimits(PortalProperties portal, Clock clock) {
        this.idle = portal.getSession().getIdleTimeout();
        this.maximum = portal.getSession().getMaxAge();
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var session = request.getSession(false);
        if (session != null && session.getAttribute(PortalOperators.SIGNED_IN_AT) instanceof Instant signedInAt
                && session.getAttribute(PortalOperators.LAST_SEEN) instanceof Instant lastSeen) {
            var now = clock.instant();
            if (now.isAfter(signedInAt.plus(maximum)) || now.isAfter(lastSeen.plus(idle))) {
                session.invalidate();
                SecurityContextHolder.clearContext();
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            session.setAttribute(PortalOperators.LAST_SEEN, now);
        }
        chain.doFilter(request, response);
    }
}
