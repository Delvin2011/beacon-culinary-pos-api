package com.optimumscs.pos.portal.customers;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * T3-2: the portal's customer management API (docs/2026-12-01-customer-management.md), at the portal's address only and
 * for operators only (T3-1's security chain; CSRF on every POST). Creating a customer and updating its database answer
 * 202: the provisioning worker does the work.
 */
@RestController
@RequestMapping("/portal/customers")
@ConditionalOnProperty(name = "app.portal.enabled", havingValue = "true")
public class PortalCustomersController {
    private final PortalCustomers customers;

    public PortalCustomersController(PortalCustomers customers) {
        this.customers = customers;
    }

    public record CreateCustomer(String slug, String name, String firstAdminEmail, String firstAdminName) {
    }

    public record Reason(String reason) {
    }

    @GetMapping
    public List<PortalCustomers.Summary> list() {
        return customers.list();
    }

    @GetMapping("/{slug}")
    public PortalCustomers.Detail detail(@PathVariable String slug) {
        return customers.detail(slug);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public PortalCustomers.Accepted create(@AuthenticationPrincipal OidcUser operator, @RequestBody CreateCustomer body) {
        return customers.create(operator, body.slug(), body.name(), body.firstAdminEmail(), body.firstAdminName());
    }

    @PostMapping("/{slug}/suspend")
    public PortalCustomers.Summary suspend(@AuthenticationPrincipal OidcUser operator, @PathVariable String slug,
                                           @RequestBody(required = false) Reason body) {
        return customers.suspend(operator, slug, body == null ? null : body.reason());
    }

    @PostMapping("/{slug}/reactivate")
    public PortalCustomers.Summary reactivate(@AuthenticationPrincipal OidcUser operator, @PathVariable String slug) {
        return customers.reactivate(operator, slug);
    }

    @PostMapping("/{slug}/archive")
    public PortalCustomers.Summary archive(@AuthenticationPrincipal OidcUser operator, @PathVariable String slug,
                                           @RequestBody(required = false) Reason body) {
        return customers.archive(operator, slug, body == null ? null : body.reason());
    }

    @PostMapping("/{slug}/update-database")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public PortalCustomers.Accepted updateDatabase(@AuthenticationPrincipal OidcUser operator, @PathVariable String slug) {
        return customers.updateDatabase(operator, slug);
    }

    @PostMapping("/{slug}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public PortalCustomers.Accepted retry(@AuthenticationPrincipal OidcUser operator, @PathVariable String slug) {
        return customers.retry(operator, slug);
    }

    /** The link once, and not kept by any cache on the way. */
    @PostMapping("/{slug}/first-admin-invite")
    public ResponseEntity<PortalCustomers.Invite> firstAdminInvite(@AuthenticationPrincipal OidcUser operator, @PathVariable String slug) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(customers.firstAdminInvite(operator, slug));
    }
}
