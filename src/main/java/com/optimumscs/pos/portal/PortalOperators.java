package com.optimumscs.pos.portal;

import com.optimumscs.pos.portal.OperatorAudit.Operator;
import com.optimumscs.pos.portal.OperatorAudit.Result;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.HashSet;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * T3-1: who a signed-in operator is. Spring Security has already checked Entra's ID token (signature, issuer = our
 * tenant, audience, nonce, expiry); here the app role "Operator" (the roles claim) becomes ROLE_OPERATOR, and a token
 * without it is refused and audited. Also the audit rows for sign-in, failed sign-in and sign-out.
 */
@Component
@ConditionalOnProperty(name = "app.portal.enabled", havingValue = "true")
public class PortalOperators implements OAuth2UserService<OidcUserRequest, OidcUser> {
    public static final String ROLE = "OPERATOR";
    static final String APP_ROLE = "Operator";
    static final String NOT_OPERATOR = "not_operator";
    static final String SIGNED_IN_AT = PortalOperators.class.getName() + ".signedInAt";
    static final String LAST_SEEN = PortalOperators.class.getName() + ".lastSeen";
    private static final Pattern ERROR_CODE = Pattern.compile("[a-z_]{1,60}");

    /** No userinfo call: the registration has no userinfo endpoint, so the ID token is the only source. */
    private final OidcUserService delegate = new OidcUserService();
    private final OperatorAudit audit;
    private final Clock clock;

    public PortalOperators(OperatorAudit audit, Clock clock) {
        this.audit = audit;
        this.clock = clock;
    }

    @Override
    public OidcUser loadUser(OidcUserRequest request) {
        var user = delegate.loadUser(request);
        var roles = user.getClaimAsStringList("roles");
        if (roles == null || !roles.contains(APP_ROLE)) {
            audit.record(identity(user), OperatorAudit.SIGN_IN_REFUSED, null, Result.REFUSED, "NO_OPERATOR_ROLE");
            throw new OAuth2AuthenticationException(new OAuth2Error(NOT_OPERATOR));
        }
        var authorities = new HashSet<GrantedAuthority>(user.getAuthorities());
        authorities.add(new SimpleGrantedAuthority("ROLE_" + ROLE));
        return new DefaultOidcUser(authorities, user.getIdToken(), "oid");
    }

    /** The session's sign-in and last-seen times (PortalSessionLimits), and the audit row. */
    void signedIn(HttpServletRequest request, Authentication authentication) {
        var now = clock.instant();
        var session = request.getSession();
        session.setAttribute(SIGNED_IN_AT, now);
        session.setAttribute(LAST_SEEN, now);
        audit.record(identity((OidcUser) authentication.getPrincipal()), OperatorAudit.SIGN_IN, null, Result.SUCCEEDED,
                null);
    }

    /** A refused role was audited in loadUser; anything else: SIGN_IN_FAILED with the OAuth2 error code, never its text. */
    void signInFailed(AuthenticationException exception) {
        if (exception instanceof OAuth2AuthenticationException oauth
                && NOT_OPERATOR.equals(oauth.getError().getErrorCode())) {
            return;
        }
        audit.record(Operator.UNKNOWN, OperatorAudit.SIGN_IN_FAILED, null, Result.FAILED, reason(exception));
    }

    void signedOut(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof OidcUser operator) {
            audit.record(identity(operator), OperatorAudit.SIGN_OUT, null, Result.SUCCEEDED, null);
        }
    }

    /** A fixed code for the audit row: the OAuth2 error code upper-cased (ACCESS_DENIED, INVALID_ID_TOKEN, …). */
    static String reason(AuthenticationException exception) {
        if (exception instanceof OAuth2AuthenticationException oauth && oauth.getError().getErrorCode() != null
                && ERROR_CODE.matcher(oauth.getError().getErrorCode()).matches()) {
            return oauth.getError().getErrorCode().toUpperCase(Locale.ROOT);
        }
        return "SIGN_IN_ERROR";
    }

    /** The operator as the ID token names them: Entra's object id, name, and email (else the sign-in name). */
    public static Operator identity(OidcUser user) {
        var email = user.getEmail() != null ? user.getEmail() : user.getPreferredUsername();
        return new Operator(user.getClaimAsString("oid"), user.getFullName(), email);
    }
}
