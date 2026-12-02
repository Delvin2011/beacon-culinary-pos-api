package com.optimumscs.pos.portal;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** T3 follow-up: only a relative path of the portal's own pages is a place to return to after a fresh sign-in. */
class PortalReturnPathTest {
    private static final String BASE = "https://admin.pos.localhost";

    @Test
    void portalPages_areAccepted() {
        for (var path : List.of("/portal/customers", "/portal/customers/abc-shop", "/portal/customers/new", "/portal/audit",
                "/portal/a_b/C-9")) {
            assertThat(PortalReturnPath.accept(path)).as(path).contains(path);
        }
    }

    @Test
    void everythingElse_isRefused() {
        for (var path : Arrays.asList(null, "", "https://evil.example/portal/x", "http://admin.pos.localhost/portal/x",
                "//evil.example", "//evil.example/portal/x", "/\\evil", "/portal\\evil", "\\\\evil", "/other/page", "/",
                "/portal", "/portal/", "/portalx/y", "/portal//x", "/portal/../evil", "/portal/./x", "/portal/%2e%2e/x",
                "/portal/x?next=//evil", "/portal/x#y", "/portal/x y", "/portal/x\n", "javascript:alert(1)",
                "/portal/" + "x".repeat(200))) {
            assertThat(PortalReturnPath.accept(path)).as(String.valueOf(path)).isEmpty();
        }
    }

    @Test
    void theReferer_counts_onlyFromThePortalsOwnAddress() {
        assertThat(PortalReturnPath.fromReferer(BASE + "/portal/customers/abc", BASE)).contains("/portal/customers/abc");
        assertThat(PortalReturnPath.fromReferer(BASE + "/portal/customers/abc?tab=runs#top", BASE)).contains("/portal/customers/abc");
        assertThat(PortalReturnPath.fromReferer(BASE + "/portal", BASE)).isEmpty();
        assertThat(PortalReturnPath.fromReferer(BASE + ".evil.example/portal/customers/abc", BASE)).isEmpty();
        assertThat(PortalReturnPath.fromReferer("https://evil.example/portal/customers/abc", BASE)).isEmpty();
        assertThat(PortalReturnPath.fromReferer("https://demo.pos.localhost/portal/customers/abc", BASE)).isEmpty();
        assertThat(PortalReturnPath.fromReferer(null, BASE)).isEmpty();
        assertThat(PortalReturnPath.fromReferer(BASE + "/portal/customers/abc", null)).isEmpty();
    }
}
