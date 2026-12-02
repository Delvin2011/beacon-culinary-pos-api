package com.optimumscs.pos.portal;

import com.optimumscs.pos.portal.OperatorAudit.Operator;
import com.optimumscs.pos.portal.OperatorAudit.Result;
import com.optimumscs.pos.support.AuthTestHelper;
import com.optimumscs.pos.support.ClockTestConfig;
import com.optimumscs.pos.support.MutableClock;
import com.optimumscs.pos.tenancy.PlatformDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.Cookie.SameSite;
import org.springframework.boot.web.servlet.server.Session.SessionTrackingMode;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T3-1: operators sign in to the vendor portal with Entra ID, end to end against a local mock issuer (MockEntra): the
 * real authorization code flow (state, nonce, PKCE, the code swapped with the client secret, the ID token checked),
 * the Operator role, one tenant, the session and its limits, CSRF, sign-out, the audit log, the portal kept apart from
 * the customers in both directions, and no secret, code or token in any audit row or log line.
 */
@SpringBootTest(properties = {
        "app.portal.enabled=true",
        "app.portal.hosts=" + PortalSignInIntegrationTests.PORTAL,
        "app.portal.base-url=https://" + PortalSignInIntegrationTests.PORTAL,
        "app.portal.entra.tenant-id=" + MockEntra.TENANT,
        "app.portal.entra.client-id=" + MockEntra.CLIENT_ID,
        "SECRET_PORTAL_ENTRA_CLIENT_SECRET=" + PortalSignInIntegrationTests.CLIENT_SECRET,
        // Written as an operator might; /portal/me answers it normalised, as customers' addresses use it.
        "app.customers.base-domain=POS.Example.Test",
        // As on the stack and in Azure: the gateway removes /api, so the API's addresses carry it and the pages don't.
        "cookie.path-prefix=/api"})
@AutoConfigureMockMvc
@Import(ClockTestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class PortalSignInIntegrationTests {
    static final String PORTAL = "admin.pos.test";
    static final String CLIENT_SECRET = "portal-client-secret-TEST-ONLY-not-real";
    private static final String CODE = "authorization-code-TEST-ONLY-7f3a";
    private static final String OID = "0f4c2d1e-1111-4a2b-9c3d-5e6f7a8b9c0d";
    private static final MockEntra ENTRA = new MockEntra();

    @DynamicPropertySource
    static void entra(DynamicPropertyRegistry registry) {
        registry.add("app.portal.entra.authority", ENTRA::authority);
    }

    @AfterAll
    static void stopEntra() {
        ENTRA.close();
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private MutableClock clock;
    @Autowired
    private PlatformDatabase platform;
    @Autowired
    private OperatorAudit audit;
    @Autowired
    private ServerProperties server;

    @BeforeEach
    void reset() {
        // A fixed clock from here on, so the session limits are exact (the tests move it on).
        clock.reset();
        clock.setInstant(Instant.now());
        platform.jdbc().update("DELETE FROM operator_audit");
    }

    @Test
    void anOperator_signsIn_andSeesTheirNameAtMe() throws Exception {
        var signIn = signIn(operator());

        assertThat(signIn.authorize()).containsEntry("client_id", MockEntra.CLIENT_ID)
                .containsEntry("response_type", "code").containsEntry("code_challenge_method", "S256")
                .containsEntry("redirect_uri", "https://" + PORTAL + "/api/portal/login/oauth2/code/entra")
                .containsKeys("state", "nonce", "code_challenge").doesNotContainKey("prompt");
        assertThat(signIn.callback().getResponse().getRedirectedUrl()).isEqualTo("https://" + PORTAL + "/");

        // The code was swapped with the client secret and the PKCE verifier matching the challenge.
        var token = ENTRA.lastTokenRequest();
        assertThat(token).containsEntry("grant_type", "authorization_code").containsEntry("code", CODE)
                .containsEntry("client_id", MockEntra.CLIENT_ID).containsEntry("client_secret", CLIENT_SECRET)
                .containsEntry("redirect_uri", "https://" + PORTAL + "/api/portal/login/oauth2/code/entra");
        assertThat(s256(token.get("code_verifier"))).isEqualTo(signIn.authorize().get("code_challenge"));

        var me = mvc.perform(portal(get("/portal/me")).session(signIn.session())).andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Ann Operator"))
                .andExpect(jsonPath("$.email").value("ann@optimumscs.com"))
                .andExpect(jsonPath("$.baseDomain").value("pos.example.test")).andReturn();
        assertThat(me.getResponse().getCookie("XSRF-TOKEN")).as("the frontend's CSRF cookie").isNotNull();

        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.action()).isEqualTo(OperatorAudit.SIGN_IN);
            assertThat(row.result()).isEqualTo(Result.SUCCEEDED);
            assertThat(row.operatorObjectId()).isEqualTo(OID);
            assertThat(row.operatorName()).isEqualTo("Ann Operator");
            assertThat(row.operatorEmail()).isEqualTo("ann@optimumscs.com");
        });
    }

    @Test
    void signedInWithoutTheOperatorRole_isRefused_andAudited() throws Exception {
        var claims = new HashMap<>(operator());
        claims.put("roles", List.of("Reader"));
        var signIn = signIn(claims);

        assertThat(signIn.callback().getResponse().getRedirectedUrl())
                .isEqualTo("https://" + PORTAL + "/portal/not-authorised");
        mvc.perform(portal(get("/portal/me")).session(signIn.session())).andExpect(status().isUnauthorized());

        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.action()).isEqualTo(OperatorAudit.SIGN_IN_REFUSED);
            assertThat(row.result()).isEqualTo(Result.REFUSED);
            assertThat(row.reason()).isEqualTo("NO_OPERATOR_ROLE");
            assertThat(row.operatorObjectId()).isEqualTo(OID);
        });
    }

    @Test
    void anIdTokenFromAnotherTenant_isRefused() throws Exception {
        var signIn = signIn(operator(), "https://login.microsoftonline.com/another-tenant/v2.0");

        assertThat(signIn.callback().getResponse().getRedirectedUrl())
                .isEqualTo("https://" + PORTAL + "/portal/not-authorised");
        mvc.perform(portal(get("/portal/me")).session(signIn.session())).andExpect(status().isUnauthorized());
        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.action()).isEqualTo(OperatorAudit.SIGN_IN_FAILED);
            assertThat(row.reason()).isEqualTo("INVALID_ID_TOKEN");
            assertThat(row.operatorObjectId()).as("no identity was proven").isNull();
        });
    }

    @Test
    void entraRefusingAnUnassignedAccount_isAudited() throws Exception {
        var session = new MockHttpSession();
        var authorize = start(session, "");
        var callback = mvc.perform(portal(get("/portal/login/oauth2/code/entra")).session(session)
                .param("error", "access_denied").param("error_description", "AADSTS50105: not assigned")
                .param("state", authorize.get("state"))).andReturn();

        assertThat(callback.getResponse().getRedirectedUrl()).isEqualTo("https://" + PORTAL + "/portal/not-authorised");
        assertThat(rows()).singleElement().satisfies(row -> {
            assertThat(row.action()).isEqualTo(OperatorAudit.SIGN_IN_FAILED);
            assertThat(row.result()).isEqualTo(Result.FAILED);
            assertThat(row.reason()).isEqualTo("ACCESS_DENIED");
        });
    }

    @Test
    void freshAsksEntraForTheCredentialsAgain() throws Exception {
        assertThat(start(new MockHttpSession(), "?fresh=true")).containsEntry("prompt", "login");
        assertThat(start(new MockHttpSession(), "")).doesNotContainKey("prompt");
    }

    /** T3 follow-up: a fresh sign-in lands back on the portal page it was asked from; anything else on the customer list. */
    @Test
    void aFreshSignIn_returnsToThePortalPage_andAnyOtherAddressLandsOnTheCustomerList() throws Exception {
        assertThat(landing("/portal/customers/abc-shop")).isEqualTo("https://" + PORTAL + "/portal/customers/abc-shop");
        for (var refused : List.of("https://evil.example/portal/customers/abc", "//evil.example", "/\\evil", "/other/page",
                "/portal/../evil", "/portal//evil.example", "/portal/x?next=//evil", "")) {
            assertThat(landing(refused)).as(refused).isEqualTo("https://" + PORTAL + "/portal");
        }
    }

    /** A fresh sign-in started with this returnTo (sent as a browser sends it), and where its end redirects. */
    private String landing(String returnTo) throws Exception {
        var session = new MockHttpSession();
        var start = mvc.perform(portal(get("/portal/oauth2/authorization/entra")).session(session)
                .param("fresh", "true").param("returnTo", returnTo)).andExpect(status().isFound()).andReturn();
        var authorize = query(start.getResponse().getRedirectedUrl());
        ENTRA.nextSignIn(operator(), authorize.get("nonce"), ENTRA.issuer());
        return mvc.perform(portal(get("/portal/login/oauth2/code/entra")).session(session)
                .param("code", CODE).param("state", authorize.get("state"))).andReturn().getResponse().getRedirectedUrl();
    }

    @Test
    void aCustomerToken_atThePortal_is401() throws Exception {
        var token = AuthTestHelper.loginAsCashier(mvc);
        mvc.perform(portal(get("/portal/me")).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
        mvc.perform(portal(get("/portal/audit")).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void theOperatorSession_atACustomerAddress_isIgnored() throws Exception {
        var signIn = signIn(operator());

        // The default host is the suite customer's address.
        mvc.perform(get("/portal/me").session(signIn.session())).andExpect(status().isNotFound())
                .andExpect(content().string(""));
        mvc.perform(get("/orders/today").session(signIn.session())).andExpect(status().isUnauthorized());
        var customerRequest = mvc.perform(get("/orders/today")).andReturn();
        assertThat(customerRequest.getRequest().getSession(false)).as("a customer request makes no session").isNull();
    }

    @Test
    void theHealthAndCustomerApis_atThePortal_are404() throws Exception {
        for (var path : List.of("/health", "/orders/today", "/auth/login")) {
            mvc.perform(portal(get(path))).andExpect(status().isNotFound()).andExpect(content().string(""));
        }
    }

    @Test
    void theSession_endsAfter30MinutesIdle() throws Exception {
        var session = signIn(operator()).session();

        clock.setInstant(clock.instant().plus(Duration.ofMinutes(29)));
        mvc.perform(portal(get("/portal/me")).session(session)).andExpect(status().isOk());
        clock.setInstant(clock.instant().plus(Duration.ofMinutes(31)));
        mvc.perform(portal(get("/portal/me")).session(session)).andExpect(status().isUnauthorized());
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void theSession_endsAfter8HoursWhateverTheUse() throws Exception {
        var session = signIn(operator()).session();

        for (var step = 1; step <= 24; step++) {
            clock.setInstant(clock.instant().plus(Duration.ofMinutes(20)));
            mvc.perform(portal(get("/portal/me")).session(session)).andExpect(status().isOk());
        }
        clock.setInstant(clock.instant().plus(Duration.ofMinutes(20)));
        mvc.perform(portal(get("/portal/me")).session(session)).andExpect(status().isUnauthorized());
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void signOut_aFormPostWithTheCsrfField_endsTheSession_signsOutAtEntra_andReturnsToTheSignInPage() throws Exception {
        var session = signIn(operator()).session();
        var xsrf = mvc.perform(portal(get("/portal/me")).session(session)).andReturn().getResponse()
                .getCookie("XSRF-TOKEN");

        mvc.perform(portal(post("/portal/logout")).session(session)).andExpect(status().isForbidden());
        assertThat(session.isInvalid()).isFalse();

        // The portal's sign-out button: a plain form, the token in its _csrf field (no header).
        var out = mvc.perform(portal(post("/portal/logout")).session(session).cookie(xsrf)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("_csrf", xsrf.getValue()))
                .andExpect(status().isFound()).andReturn();
        var location = out.getResponse().getRedirectedUrl();
        assertThat(location).startsWith(ENTRA.authority() + "/" + MockEntra.TENANT + "/oauth2/v2.0/logout?");
        assertThat(query(location)).containsEntry("post_logout_redirect_uri", "https://" + PORTAL + "/portal/sign-in");
        assertThat(session.isInvalid()).isTrue();
        assertThat(rows()).extracting(OperatorAudit.Entry::action)
                .containsExactly(OperatorAudit.SIGN_OUT, OperatorAudit.SIGN_IN);
    }

    @Test
    void signOut_withNoSession_goesStraightToTheSignInPage() throws Exception {
        // As a browser whose session has ended: the XSRF-TOKEN cookie, and its value in the form's _csrf field.
        mvc.perform(portal(post("/portal/logout")).cookie(new jakarta.servlet.http.Cookie("XSRF-TOKEN", "token-after-expiry"))
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("_csrf", "token-after-expiry"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("https://" + PORTAL + "/portal/sign-in"));
        assertThat(rows()).as("no one signed out").isEmpty();
    }

    @Test
    void theCsrfCookie_isHostOnlySecureAndReadable_onPathRoot() throws Exception {
        var session = signIn(operator()).session();
        var xsrf = mvc.perform(portal(get("/portal/me")).session(session)).andReturn().getResponse()
                .getCookie("XSRF-TOKEN");

        assertThat(xsrf).isNotNull();
        assertThat(xsrf.getPath()).isEqualTo("/");
        assertThat(xsrf.getSecure()).isTrue();
        assertThat(xsrf.isHttpOnly()).as("the portal's pages read it").isFalse();
        assertThat(xsrf.getDomain()).as("host-only").isNull();
    }

    @Test
    void theAudit_isNewestFirst_pagedAndForOperatorsOnly() throws Exception {
        var session = signIn(operator()).session();
        audit.record(Operator.UNKNOWN, OperatorAudit.SIGN_IN_FAILED, "second", Result.FAILED, "ACCESS_DENIED");
        audit.record(Operator.UNKNOWN, OperatorAudit.SIGN_IN_FAILED, "third", Result.FAILED, "ACCESS_DENIED");

        mvc.perform(portal(get("/portal/audit")).param("size", "2").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].target").value("third"))
                .andExpect(jsonPath("$.items[1].target").value("second"))
                .andExpect(jsonPath("$.hasMore").value(true));
        mvc.perform(portal(get("/portal/audit")).param("size", "101").session(session))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_PAGE"));
        mvc.perform(portal(get("/portal/audit"))).andExpect(status().isUnauthorized());
    }

    @Test
    void theSessionCookie_isThePortalsOwn() {
        var session = server.getServlet().getSession();
        assertThat(session.getCookie().getName()).isEqualTo("POS_PORTAL");
        assertThat(session.getCookie().getHttpOnly()).isTrue();
        assertThat(session.getCookie().getSecure()).isTrue();
        assertThat(session.getCookie().getSameSite()).isEqualTo(SameSite.LAX);
        assertThat(session.getCookie().getPath()).isEqualTo("/api/portal");
        assertThat(session.getCookie().getDomain()).as("host-only").isNull();
        assertThat(session.getTrackingModes()).containsExactly(SessionTrackingMode.COOKIE);
        assertThat(session.getTimeout()).isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    void noSecretCodeOrTokenAnywhere(CapturedOutput output) throws Exception {
        // Only this test's output: MockMvc prints a failed test's requests (codes included), a test-only diagnostic.
        var from = output.getAll().length();
        var signedIn = signIn(operator());
        var xsrf = mvc.perform(portal(get("/portal/me")).session(signedIn.session())).andReturn().getResponse()
                .getCookie("XSRF-TOKEN");
        mvc.perform(portal(post("/portal/logout")).session(signedIn.session()).cookie(xsrf)
                .header("X-XSRF-TOKEN", xsrf.getValue()));
        var refused = new HashMap<>(operator());
        refused.put("roles", List.of());
        signIn(refused);

        var secrets = new ArrayList<>(List.of(CLIENT_SECRET, CODE, ENTRA.accessToken(), xsrf.getValue(),
                ENTRA.lastTokenRequest().get("code_verifier")));
        secrets.addAll(ENTRA.idTokens());
        var auditText = platform.jdbc().queryForList("SELECT * FROM operator_audit").toString();
        for (var secret : secrets) {
            assertThat(output.getAll().substring(from)).as("the log").doesNotContain(secret);
            assertThat(auditText).as("the audit rows").doesNotContain(secret);
        }
    }

    // --- helpers ---

    private record SignIn(MockHttpSession session, Map<String, String> authorize, MvcResult callback) {
    }

    private static Map<String, Object> operator() {
        return Map.of("oid", OID, "name", "Ann Operator", "email", "ann@optimumscs.com",
                "preferred_username", "ann@optimumscs.com", "roles", List.of("Operator"),
                "auth_time", Instant.now().getEpochSecond());
    }

    private SignIn signIn(Map<String, Object> claims) throws Exception {
        return signIn(claims, ENTRA.issuer());
    }

    /** Start, then come back from "Entra" with a code whose ID token carries these claims and this issuer. */
    private SignIn signIn(Map<String, Object> claims, String issuer) throws Exception {
        var session = new MockHttpSession();
        var authorize = start(session, "");
        ENTRA.nextSignIn(claims, authorize.get("nonce"), issuer);
        var callback = mvc.perform(portal(get("/portal/login/oauth2/code/entra")).session(session)
                .param("code", CODE).param("state", authorize.get("state"))).andReturn();
        return new SignIn(session, authorize, callback);
    }

    /** The sign-in's start: the redirect to Entra's authorize endpoint, as its query parameters. */
    private Map<String, String> start(MockHttpSession session, String query) throws Exception {
        var start = mvc.perform(portal(get("/portal/oauth2/authorization/entra" + query)).session(session))
                .andExpect(status().isFound()).andReturn();
        var location = start.getResponse().getRedirectedUrl();
        assertThat(location).startsWith(ENTRA.authority() + "/" + MockEntra.TENANT + "/oauth2/v2.0/authorize?");
        return query(location);
    }

    private static Map<String, String> query(String url) {
        var parameters = new LinkedHashMap<String, String>();
        UriComponentsBuilder.fromUriString(url).build().getQueryParams().forEach((name, values) ->
                parameters.put(name, values.get(0) == null ? "" : URLDecoder.decode(values.get(0), StandardCharsets.UTF_8)));
        return parameters;
    }

    private static MockHttpServletRequestBuilder portal(MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.HOST, PORTAL);
    }

    private List<OperatorAudit.Entry> rows() {
        return audit.page(0, 100).items();
    }

    private static String s256(String verifier) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }
}
