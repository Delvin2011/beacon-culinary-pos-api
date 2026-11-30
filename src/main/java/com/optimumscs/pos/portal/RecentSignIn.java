package com.optimumscs.pos.portal;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * T3-1, for T3-2's risky actions (archiving a customer, for one): {@link #require} passes when the operator entered
 * their credentials at Entra within app.portal.recent-sign-in (the ID token's auth_time, an optional claim the app
 * registration adds); otherwise {@link RecentSignInRequiredException}, answered 401 RECENT_SIGN_IN_REQUIRED with the
 * re-sign-in address (?fresh=true: Entra asks for the credentials again). No auth_time: never recent.
 */
@Component
@ConditionalOnProperty(name = "app.portal.enabled", havingValue = "true")
public class RecentSignIn {
    public static final String CODE = "RECENT_SIGN_IN_REQUIRED";

    private final Clock clock;
    private final Duration window;
    private final String signInUrl;

    public RecentSignIn(PortalProperties portal, Clock clock, @Value("${cookie.path-prefix:}") String pathPrefix) {
        this.clock = clock;
        this.window = portal.getRecentSignIn();
        this.signInUrl = pathPrefix + PortalSecurityConfig.AUTHORIZATION_BASE + "/" + PortalSecurityConfig.REGISTRATION
                + "?fresh=true";
    }

    public void require(OidcUser operator) {
        var authenticatedAt = operator.getAuthenticatedAt();
        if (authenticatedAt == null || authenticatedAt.isBefore(clock.instant().minus(window))) {
            throw new RecentSignInRequiredException(signInUrl);
        }
    }

    /** The operator must sign in again before this action; signInUrl is where to send them. */
    public static class RecentSignInRequiredException extends RuntimeException {
        private final String signInUrl;

        public RecentSignInRequiredException(String signInUrl) {
            super("A recent sign-in is required");
            this.signInUrl = signInUrl;
        }

        public String signInUrl() {
            return signInUrl;
        }
    }
}
