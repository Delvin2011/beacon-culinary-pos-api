package com.optimumscs.pos.portal;

import com.optimumscs.pos.portal.RecentSignIn.RecentSignInRequiredException;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** T3-1: the recent-sign-in helper T3-2 applies to risky actions: auth_time within 10 minutes, or a fresh sign-in. */
class RecentSignInTest {
    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");
    private final RecentSignIn recent = new RecentSignIn(new PortalProperties(), Clock.fixed(NOW, ZoneOffset.UTC), "/api");

    @Test
    void aSignInWithinTenMinutes_passes() {
        assertThatCode(() -> recent.require(operator(NOW.minus(Duration.ofMinutes(5))))).doesNotThrowAnyException();
        assertThatCode(() -> recent.require(operator(NOW.minus(Duration.ofMinutes(10))))).doesNotThrowAnyException();
    }

    @Test
    void anOlderSignIn_asksForAFreshOne() {
        var refused = catchThrowableOfType(() -> recent.require(operator(NOW.minus(Duration.ofMinutes(11)))),
                RecentSignInRequiredException.class);
        assertThat(refused).isNotNull();
        assertThat(refused.signInUrl()).isEqualTo("/api/portal/oauth2/authorization/entra?fresh=true");
    }

    @Test
    void noAuthTime_isNeverRecent() {
        assertThat(catchThrowableOfType(() -> recent.require(operator(null)), RecentSignInRequiredException.class))
                .isNotNull();
    }

    private static OidcUser operator(Instant authTime) {
        var token = OidcIdToken.withTokenValue("id-token").subject("subject").claim("oid", "object-id")
                .issuedAt(NOW.minusSeconds(60)).expiresAt(NOW.plusSeconds(3600));
        if (authTime != null) {
            token.authTime(authTime);
        }
        return new DefaultOidcUser(List.of(), token.build(), "oid");
    }
}
