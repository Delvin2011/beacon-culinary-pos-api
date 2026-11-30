package com.optimumscs.pos.portal;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * T3-1: the portal's API (docs/2026-11-30-operator-sign-in.md), at the portal's address only, operators only (the
 * portal's security chain), except the not-authorised page.
 */
@RestController
@RequestMapping("/portal")
@ConditionalOnProperty(name = "app.portal.enabled", havingValue = "true")
public class PortalController {
    private final OperatorAudit audit;
    private final String notAuthorisedPage;

    public PortalController(OperatorAudit audit, @Value("${cookie.path-prefix:}") String pathPrefix) {
        this.audit = audit;
        var signIn = pathPrefix + PortalSecurityConfig.AUTHORIZATION_BASE + "/" + PortalSecurityConfig.REGISTRATION
                + "?fresh=true";
        this.notAuthorisedPage = """
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8"><title>Not authorised</title>
                <meta name="viewport" content="width=device-width, initial-scale=1"></head>
                <body style="font-family: system-ui, sans-serif; max-width: 36rem; margin: 4rem auto; padding: 0 1rem">
                <h1>Not authorised</h1>
                <p>This Microsoft account isn't authorised for the OptimumSCS portal. If you need access, ask an
                OptimumSCS administrator to assign you the Operator role.</p>
                <p><a href="%s">Sign in with a different account</a></p>
                </body></html>
                """.formatted(signIn);
    }

    public record Me(String name, String email) {
    }

    /** The signed-in operator, for the portal's header. Also sets the XSRF-TOKEN cookie on the frontend's first call. */
    @GetMapping("/me")
    public Me me(@AuthenticationPrincipal OidcUser operator, CsrfToken csrf) {
        csrf.getToken();
        var who = PortalOperators.identity(operator);
        return new Me(who.name(), who.email());
    }

    /** Newest first, paged (size 1 to 100). */
    @GetMapping("/audit")
    public OperatorAudit.Page audit(@RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        return audit.page(page, size);
    }

    /** Where a refused or failed sign-in lands: says so, shows nothing else. */
    @GetMapping("/not-authorised")
    public ResponseEntity<String> notAuthorised() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore())
                .contentType(MediaType.TEXT_HTML).body(notAuthorisedPage);
    }
}
