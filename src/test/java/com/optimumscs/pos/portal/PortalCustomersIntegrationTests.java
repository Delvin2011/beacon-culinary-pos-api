package com.optimumscs.pos.portal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.optimumscs.pos.auth.invite.InviteTokens;
import com.optimumscs.pos.support.MutableClock;
import com.optimumscs.pos.support.baseline.ThrowawayDatabase;
import com.optimumscs.pos.support.tenancy.MultiCustomerFixture;
import com.optimumscs.pos.support.tenancy.MultiCustomerIntegrationTest;
import com.optimumscs.pos.tenancy.CustomerDirectory;
import com.optimumscs.pos.tenancy.CustomerNames;
import com.optimumscs.pos.tenancy.routing.AppSchemaVersion;
import com.optimumscs.pos.tenancy.routing.CustomerPools;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T3-2: the portal's customer management API, end to end over the multi-customer fixture (its platform database and
 * customer pools), with operators signed in through the local mock issuer (MockEntra). Operators only, the portal's
 * address only, CSRF on every write, every write audited (refusals too); creating validates the slug (rule, "--",
 * reserved names, duplicates) and queues the worker; suspend, reactivate and archive (a recent sign-in) reach the
 * customer's address at once on this instance, and archiving closes its pool; database updates and retries are queued;
 * the first admin's link is returned once and never logged, audited or stored; the checklist reports counts only.
 * Two throwaway customers (charlie, delta) are made here and removed afterwards; alpha and bravo are left as they were.
 */
@TestPropertySource(properties = {
        "app.portal.enabled=true",
        "app.portal.hosts=" + PortalCustomersIntegrationTests.PORTAL,
        "app.portal.base-url=https://" + PortalCustomersIntegrationTests.PORTAL,
        "app.portal.entra.tenant-id=" + MockEntra.TENANT,
        "app.portal.entra.client-id=" + MockEntra.CLIENT_ID,
        "SECRET_PORTAL_ENTRA_CLIENT_SECRET=portal-client-secret-TEST-ONLY-not-real"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class PortalCustomersIntegrationTests extends MultiCustomerIntegrationTest {
    static final String PORTAL = "admin.pos.test";
    private static final MockEntra ENTRA = new MockEntra();
    private static final String SUFFIX = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
    private static final String CHARLIE = "charlie" + SUFFIX;
    private static final String DELTA = "delta" + SUFFIX;

    @DynamicPropertySource
    static void entra(DynamicPropertyRegistry registry) {
        registry.add("app.portal.entra.authority", ENTRA::authority);
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private MutableClock clock;
    @Autowired
    private CustomerDirectory directory;
    @Autowired
    private CustomerPools pools;
    @Autowired
    private OperatorAudit audit;
    @Autowired
    private Environment environment;
    @Autowired
    private ObjectMapper json;

    private final List<ThrowawayDatabase> databases = new ArrayList<>();
    private final List<String> slugs = new ArrayList<>();
    private JdbcTemplate platform;

    @BeforeAll
    void customers() throws SQLException {
        platform = MultiCustomerFixture.get().platform();
        for (var slug : List.of(CHARLIE, DELTA)) {
            var db = ThrowawayDatabase.create(environment.getRequiredProperty("spring.datasource.url"),
                    environment.getRequiredProperty("spring.datasource.username"),
                    environment.getRequiredProperty("spring.datasource.password"), "T32" + slug.substring(0, 5), "SQL_Latin1_General_CP1_CI_AS");
            databases.add(db);
            db.flyway("classpath:db/migration", "classpath:db/baseline").migrate();
            MultiCustomerFixture.get().allowAppLogin(new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    db.url(), db.username(), db.password())));
            var location = platform.queryForMap("SELECT server_host, server_port, connection_options FROM tenant_databases d "
                    + "JOIN tenants t ON t.id = d.tenant_id WHERE t.slug = 'alpha'");
            var id = platform.queryForObject("INSERT INTO tenants (slug, display_name, status) OUTPUT INSERTED.id VALUES (?, ?, 'ACTIVE')",
                    Long.class, slug, "Customer " + slug);
            platform.update("INSERT INTO tenant_hosts (tenant_id, host, is_primary) VALUES (?, ?, 1)", id, slug + ".pos.localhost");
            // The fixture's app login, by alpha's secret names.
            platform.update("INSERT INTO tenant_databases (tenant_id, server_host, server_port, database_name, connection_options, "
                            + "login_secret_name, password_secret_name, built_from_baseline, last_migrated_version) VALUES (?, ?, ?, ?, ?, "
                            + "'alpha-db-login', 'alpha-db-password', 1, ?)", id, location.get("server_host"), location.get("server_port"),
                    db.name(), location.get("connection_options"), AppSchemaVersion.latest().getVersion());
            slugs.add(slug);
        }
        directory.refresh();
    }

    @AfterAll
    void remove() throws SQLException {
        ENTRA.close();
        for (var slug : slugs) {
            var id = "(SELECT id FROM tenants WHERE slug = '" + slug + "')";
            platform.update("DELETE FROM provisioning_runs WHERE tenant_id = " + id + " OR tenant_slug = '" + slug + "'");
            platform.update("DELETE FROM provisioning_requests WHERE tenant_id = " + id);
            platform.update("DELETE FROM tenant_databases WHERE tenant_id = " + id);
            platform.update("DELETE FROM tenant_hosts WHERE tenant_id = " + id);
            platform.update("DELETE FROM tenants WHERE slug = '" + slug + "'");
        }
        platform.update("DELETE FROM provisioning_requests WHERE tenant_id = (SELECT id FROM tenants WHERE slug = 'alpha')");
        directory.refresh();
        pools.sweep();
        for (var db : databases) {
            db.close();
        }
    }

    @BeforeEach
    void reset() {
        clock.reset();
        clock.setInstant(Instant.now());
    }

    @Test
    void operatorsOnly_atThePortalOnly_andEveryWriteNeedsCsrf() throws Exception {
        mvc.perform(portal(get("/portal/customers"))).andExpect(status().isUnauthorized());
        mvc.perform(get("/portal/customers").header(HttpHeaders.HOST, "alpha.pos.localhost")).andExpect(status().isNotFound());
        var session = signIn(Instant.now());
        mvc.perform(portal(get("/portal/customers")).session(session)).andExpect(status().isOk());
        mvc.perform(get("/portal/customers").header(HttpHeaders.HOST, "alpha.pos.localhost").session(session))
                .andExpect(status().isNotFound());

        // Signed in, but no CSRF token: refused before anything happens.
        for (var path : List.of("/portal/customers", "/portal/customers/" + DELTA + "/suspend", "/portal/customers/" + DELTA + "/reactivate",
                "/portal/customers/" + DELTA + "/archive", "/portal/customers/" + DELTA + "/update-database",
                "/portal/customers/" + DELTA + "/retry", "/portal/customers/" + DELTA + "/first-admin-invite")) {
            mvc.perform(portal(post(path)).session(session).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"x\"}"))
                    .andExpect(status().isForbidden());
        }
        assertThat(statusOf(DELTA)).isEqualTo("ACTIVE");
    }

    @Test
    void creating_validatesTheSlug_refusesReservedAndTakenNames_queuesTheWorker_andIsAudited() throws Exception {
        var session = signIn(Instant.now());
        var csrf = csrf(session);
        for (var bad : List.of("ab", "Upper", "under_score", "-lead", "trail-", "two--hyphens", "a b c", "x".repeat(41))) {
            create(session, csrf, bad).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_SLUG"));
        }
        for (var reserved : CustomerNames.RESERVED) {
            create(session, csrf, reserved).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("RESERVED_SLUG"));
        }
        var slug = "echo" + SUFFIX;
        slugs.add(slug);
        mvc.perform(withCsrf(portal(post("/portal/customers")), session, csrf).content(body(slug, "Echo Foods", "not-an-email", "Eve Admin")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_FIRST_ADMIN_EMAIL"));
        mvc.perform(withCsrf(portal(post("/portal/customers")), session, csrf).content(body(slug, " ", "eve@echo.test", "Eve Admin")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_NAME"));

        create(session, csrf, slug).andExpect(status().isAccepted()).andExpect(jsonPath("$.slug").value(slug))
                .andExpect(jsonPath("$.status").value("PROVISIONING")).andExpect(jsonPath("$.requestId").isNumber());
        create(session, csrf, slug).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SLUG_TAKEN"));
        create(session, csrf, "alpha").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SLUG_TAKEN"));

        assertThat(platform.queryForMap("SELECT t.status, h.host, h.is_primary FROM tenants t JOIN tenant_hosts h ON h.tenant_id = t.id "
                + "WHERE t.slug = ?", slug)).containsEntry("status", "PROVISIONING").containsEntry("host", slug + ".pos.localhost")
                .containsEntry("is_primary", true);
        assertThat(platform.queryForMap("SELECT r.kind, r.state, r.requested_by, r.first_admin_name, r.first_admin_email FROM provisioning_requests r "
                + "JOIN tenants t ON t.id = r.tenant_id WHERE t.slug = ?", slug)).containsEntry("kind", "PROVISION")
                .containsEntry("state", "QUEUED").containsEntry("requested_by", "ann@optimumscs.com")
                .containsEntry("first_admin_name", "Eve Admin").containsEntry("first_admin_email", "eve@" + slug + ".test");
        mvc.perform(portal(get("/portal/customers")).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.slug == '" + slug + "')].status").value("PROVISIONING"))
                .andExpect(jsonPath("$[?(@.slug == '" + slug + "')].openRequest.state").value("QUEUED"))
                .andExpect(jsonPath("$[?(@.slug == '" + slug + "')].lastRun.action").value("CREATE"))
                .andExpect(jsonPath("$[?(@.slug == '" + slug + "')].checklist.done").value(0));

        // While PROVISIONING: no database update, no invite, no archive while the worker has it, nothing to retry yet.
        action(session, csrf, slug, "update-database").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WRONG_STATUS"));
        action(session, csrf, slug, "first-admin-invite").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WRONG_STATUS"));
        action(session, csrf, slug, "archive", "{\"reason\":\"Duplicate\"}").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_OPEN"));
        action(session, csrf, slug, "retry").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOTHING_TO_RETRY"));
        // The worker fails it; a retry queues it again with the same first admin.
        platform.update("UPDATE r SET state = 'FAILED', message = 'LOGINS: test' FROM provisioning_requests r JOIN tenants t ON t.id = r.tenant_id "
                + "WHERE t.slug = ?", slug);
        action(session, csrf, slug, "retry").andExpect(status().isAccepted());
        assertThat(platform.queryForList("SELECT CONCAT(r.state, ':', r.first_admin_email) FROM provisioning_requests r JOIN tenants t "
                + "ON t.id = r.tenant_id WHERE t.slug = ? ORDER BY r.id", String.class, slug))
                .containsExactly("FAILED:eve@" + slug + ".test", "QUEUED:eve@" + slug + ".test");
        mvc.perform(portal(get("/portal/customers/nobody" + SUFFIX)).session(session)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CUSTOMER_NOT_FOUND"));

        assertThat(auditOf(slug)).contains("CUSTOMER_CREATE:SUCCEEDED:", "CUSTOMER_CREATE:REFUSED:SLUG_TAKEN",
                "CUSTOMER_CREATE:REFUSED:INVALID_FIRST_ADMIN_EMAIL", "CUSTOMER_UPDATE_DATABASE:REFUSED:WRONG_STATUS",
                "CUSTOMER_RETRY:REFUSED:NOTHING_TO_RETRY", "CUSTOMER_RETRY:SUCCEEDED:");
        assertThat(auditOf("admin")).contains("CUSTOMER_CREATE:REFUSED:RESERVED_SLUG");
    }

    @Test
    void suspendReactivateAndArchive_reachTheCustomersAddressAtOnce_andArchivingNeedsARecentSignIn() throws Exception {
        var host = CHARLIE + ".pos.localhost";
        var session = signIn(Instant.now());
        var csrf = csrf(session);
        mvc.perform(get("/health").header(HttpHeaders.HOST, host)).andExpect(status().isOk());

        action(session, csrf, CHARLIE, "suspend", "{}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REASON"));
        action(session, csrf, CHARLIE, "reactivate").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WRONG_STATUS"));
        action(session, csrf, CHARLIE, "suspend", "{\"reason\":\"Unpaid invoice INV-1042\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUSPENDED"));
        mvc.perform(get("/health").header(HttpHeaders.HOST, host)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CUSTOMER_SUSPENDED"));
        action(session, csrf, CHARLIE, "reactivate").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        mvc.perform(get("/health").header(HttpHeaders.HOST, host)).andExpect(status().isOk());
        assertThat(pools.hasPool(CHARLIE)).isTrue();

        // Signed in an hour ago: archiving asks for a fresh sign-in, and nothing changes.
        var old = signIn(Instant.now().minusSeconds(3600));
        var oldCsrf = csrf(old);
        action(old, oldCsrf, CHARLIE, "archive", "{\"reason\":\"Contract ended\"}").andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(RecentSignIn.CODE)).andExpect(jsonPath("$.details.signInUrl").exists());
        assertThat(statusOf(CHARLIE)).isEqualTo("ACTIVE");

        action(session, csrf, CHARLIE, "archive", "{\"reason\":\"Contract ended\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ARCHIVED"));
        mvc.perform(get("/health").header(HttpHeaders.HOST, host)).andExpect(status().isNotFound());
        assertThat(pools.hasPool(CHARLIE)).as("its pool closed").isFalse();
        action(session, csrf, CHARLIE, "reactivate").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("WRONG_STATUS"));

        assertThat(auditOf(CHARLIE)).contains("CUSTOMER_SUSPEND:REFUSED:INVALID_REASON", "CUSTOMER_SUSPEND:SUCCEEDED:",
                "CUSTOMER_REACTIVATE:SUCCEEDED:", "CUSTOMER_ARCHIVE:REFUSED:RECENT_SIGN_IN_REQUIRED", "CUSTOMER_ARCHIVE:SUCCEEDED:");
        assertThat(platform.queryForList("SELECT detail FROM operator_audit WHERE target = ? AND result = 'SUCCEEDED' "
                + "AND detail IS NOT NULL ORDER BY id", String.class, CHARLIE)).containsExactly("Unpaid invoice INV-1042", "Contract ended");
        assertThat(platform.queryForList("SELECT CONCAT(action, ':', outcome, ':', operator) FROM provisioning_runs WHERE tenant_slug = ? "
                + "ORDER BY id", String.class, CHARLIE)).containsExactly("SUSPEND:SUCCEEDED:ann@optimumscs.com",
                "REACTIVATE:SUCCEEDED:ann@optimumscs.com", "ARCHIVE:SUCCEEDED:ann@optimumscs.com");
    }

    @Test
    void aDatabaseUpdate_isQueuedForTheWorker_oncePerCustomer() throws Exception {
        var session = signIn(Instant.now());
        var csrf = csrf(session);
        action(session, csrf, "alpha", "update-database").andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("ACTIVE"));
        action(session, csrf, "alpha", "update-database").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_OPEN"));
        assertThat(platform.queryForList("SELECT CONCAT(r.kind, ':', r.state) FROM provisioning_requests r JOIN tenants t ON t.id = r.tenant_id "
                + "WHERE t.slug = 'alpha'", String.class)).containsExactly("MIGRATE:QUEUED");
        platform.update("DELETE FROM provisioning_requests WHERE tenant_id = (SELECT id FROM tenants WHERE slug = 'alpha')");
    }

    @Test
    void theFirstAdminsLink_isReturnedOnce_replacesTheLastOne_andIsNeverLoggedAuditedOrStored(CapturedOutput output) throws Exception {
        var direct = directTo(DELTA);
        direct.update("INSERT INTO users (name, email, password, role, pin_hash, active) VALUES (N'Dee Admin', N'dee@delta.test', NULL, 'ADMIN', NULL, 1)");
        var session = signIn(Instant.now());
        var csrf = csrf(session);

        var first = action(session, csrf, DELTA, "first-admin-invite").andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store")).andReturn().getResponse().getContentAsString();
        var link = json.readTree(first).get("link").asText();
        assertThat(link).startsWith("https://" + DELTA + ".pos.localhost/invite#t=");
        var token = link.substring(link.indexOf("#t=") + 3);
        var second = json.readTree(action(session, csrf, DELTA, "first-admin-invite").andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString()).get("link").asText();
        assertThat(second).isNotEqualTo(link);

        // Only its hash in the customer's database; the first link revoked by the second.
        assertThat(direct.queryForList("SELECT CONCAT(token_hash, ':', ISNULL(revoke_reason, '-')) FROM user_invites ORDER BY id", String.class))
                .containsExactly(InviteTokens.hash(token) + ":REPLACED", InviteTokens.hash(second.substring(second.indexOf("#t=") + 3)) + ":-");
        for (var secret : List.of(token, second.substring(second.indexOf("#t=") + 3))) {
            assertThat(output.getAll()).doesNotContain(secret);
            assertThat(String.join("\n", platform.queryForList("SELECT CONCAT(ISNULL(target, ''), ISNULL(reason, ''), ISNULL(detail, '')) "
                    + "FROM operator_audit", String.class))).doesNotContain(secret);
            assertThat(String.join("\n", platform.queryForList("SELECT ISNULL(message, '') FROM provisioning_runs", String.class)))
                    .doesNotContain(secret);
        }
        assertThat(auditOf(DELTA)).containsExactly("FIRST_ADMIN_INVITE:SUCCEEDED:", "FIRST_ADMIN_INVITE:SUCCEEDED:");

        // The checklist: counts only, nothing of the customer's own data.
        var detail = mvc.perform(portal(get("/portal/customers/" + DELTA)).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.checklist.countsRead").value(true))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'DATABASE_READY')].done").value(true))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'SCHEMA_CURRENT')].done").value(true))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'FIRST_ADMIN_INVITED')].count").value(2))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'INVITE_ACCEPTED')].done").value(false))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'MENU_ITEMS')].count").value(0))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'TILL_REGISTERED')].count").value(0))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'FIRST_SALE')].done").value(false))
                .andExpect(jsonPath("$.customer.checklist.done").value(3))
                .andReturn().getResponse().getContentAsString();
        assertThat(detail).doesNotContain("dee@delta.test").doesNotContain("Dee Admin");

        // A menu item: kept counts for a minute, then read again.
        direct.update("INSERT INTO meal_catalog (name, price, active, category_id) VALUES (N'T32 secret soup', 12.50, 1, "
                + "(SELECT TOP (1) id FROM catalog_categories ORDER BY id))");
        mvc.perform(portal(get("/portal/customers/" + DELTA)).session(session))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'MENU_ITEMS')].count").value(0));
        clock.setInstant(clock.instant().plusSeconds(61));
        var later = mvc.perform(portal(get("/portal/customers/" + DELTA)).session(session))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'MENU_ITEMS')].count").value(1))
                .andExpect(jsonPath("$.checklist.items[?(@.key == 'MENU_ITEMS')].done").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(later).doesNotContain("T32 secret soup").doesNotContain("12.5");

        // Once an admin has set up their sign-in, the portal issues no more first-admin links.
        direct.update("UPDATE users SET password = 'x' WHERE email = 'dee@delta.test'");
        action(session, csrf, DELTA, "first-admin-invite").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FIRST_ADMIN_SET_UP"));
    }

    // --- helpers -------------------------------------------------------------------------------------------------------

    private ResultActions create(MockHttpSession session, Cookie csrf, String slug) throws Exception {
        return mvc.perform(withCsrf(portal(post("/portal/customers")), session, csrf)
                .content(body(slug, "Customer " + slug, "eve@" + slug + ".test", "Eve Admin")));
    }

    private ResultActions action(MockHttpSession session, Cookie csrf, String slug, String action) throws Exception {
        return action(session, csrf, slug, action, null);
    }

    private ResultActions action(MockHttpSession session, Cookie csrf, String slug, String action, String content) throws Exception {
        var request = withCsrf(portal(post("/portal/customers/" + slug + "/" + action)), session, csrf);
        return mvc.perform(content == null ? request : request.content(content));
    }

    private String body(String slug, String name, String email, String admin) throws Exception {
        var map = new LinkedHashMap<String, String>();
        map.put("slug", slug);
        map.put("name", name);
        map.put("firstAdminEmail", email);
        map.put("firstAdminName", admin);
        return json.writeValueAsString(map);
    }

    private static MockHttpServletRequestBuilder withCsrf(MockHttpServletRequestBuilder request, MockHttpSession session, Cookie csrf) {
        return request.session(session).cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue()).contentType(MediaType.APPLICATION_JSON);
    }

    private Cookie csrf(MockHttpSession session) throws Exception {
        return mvc.perform(portal(get("/portal/me")).session(session)).andExpect(status().isOk()).andReturn().getResponse()
                .getCookie("XSRF-TOKEN");
    }

    private MockHttpSession signIn(Instant authenticatedAt) throws Exception {
        var session = new MockHttpSession();
        var start = mvc.perform(portal(get("/portal/oauth2/authorization/entra")).session(session)).andExpect(status().isFound())
                .andReturn().getResponse().getRedirectedUrl();
        var query = new LinkedHashMap<String, String>();
        UriComponentsBuilder.fromUriString(start).build().getQueryParams().forEach((name, values) ->
                query.put(name, values.get(0) == null ? "" : URLDecoder.decode(values.get(0), StandardCharsets.UTF_8)));
        ENTRA.nextSignIn(Map.of("oid", "0f4c2d1e-2222-4a2b-9c3d-5e6f7a8b9c0d", "name", "Ann Operator", "email", "ann@optimumscs.com",
                "preferred_username", "ann@optimumscs.com", "roles", List.of("Operator"), "auth_time", authenticatedAt.getEpochSecond()),
                query.get("nonce"), ENTRA.issuer());
        mvc.perform(portal(get("/portal/login/oauth2/code/entra")).session(session).param("code", "code-TEST-ONLY")
                .param("state", query.get("state"))).andExpect(status().isFound());
        return session;
    }

    private static MockHttpServletRequestBuilder portal(MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.HOST, PORTAL);
    }

    private String statusOf(String slug) {
        return platform.queryForObject("SELECT status FROM tenants WHERE slug = ?", String.class, slug);
    }

    /** action:result:reason for the target, oldest first. */
    private List<String> auditOf(String target) {
        return platform.queryForList("SELECT CONCAT(action, ':', result, ':', ISNULL(reason, '')) FROM operator_audit WHERE target = ? "
                + "ORDER BY id", String.class, target);
    }

    private JdbcTemplate directTo(String slug) {
        var db = databases.get(slugs.indexOf(slug));
        return new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(db.url(), db.username(), db.password()));
    }
}
