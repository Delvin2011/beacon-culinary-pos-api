package com.optimumscs.pos.portal;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * T3-1: the portal's API (docs/2026-11-30-operator-sign-in.md), at the portal's address only, operators only (the
 * portal's security chain). Its pages (sign-in, not authorised) are the frontend's.
 */
@RestController
@RequestMapping("/portal")
@ConditionalOnProperty(name = "app.portal.enabled", havingValue = "true")
public class PortalController {
    private final OperatorAudit audit;

    public PortalController(OperatorAudit audit) {
        this.audit = audit;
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
}
