package com.optimumscs.pos.portal;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * T3-1: {@code app.portal.*}, the vendor portal's settings (docs/2026-11-30-operator-sign-in.md). The client secret is
 * not one of them: SecretResolver's {@link #CLIENT_SECRET_NAME} (SECRET_PORTAL_ENTRA_CLIENT_SECRET locally, the same
 * name in Key Vault in T1-0b).
 */
@ConfigurationProperties(prefix = "app.portal")
public class PortalProperties {
    public static final String CLIENT_SECRET_NAME = "portal-entra-client-secret";
    /** https, a host and an optional port, nothing after: the portal's public origin. */
    private static final Pattern ORIGIN = Pattern.compile("https://[A-Za-z0-9.-]+(:\\d{1,5})?");

    private boolean enabled;
    private List<String> hosts = new ArrayList<>();
    private String baseUrl;
    private final Entra entra = new Entra();
    private final Session session = new Session();
    private Duration recentSignIn = Duration.ofMinutes(10);

    /** What is missing or wrong, by setting name (never a value); empty when the portal can start. */
    public List<String> problems() {
        var problems = new ArrayList<String>();
        if (hosts == null || hosts.stream().allMatch(host -> host == null || host.isBlank())) {
            problems.add("app.portal.hosts (APP_PORTAL_HOSTS) is not set");
        }
        if (baseUrl == null || !ORIGIN.matcher(baseUrl).matches()) {
            problems.add("app.portal.base-url (APP_PORTAL_BASEURL) must be https://<host>[:<port>] with no path");
        }
        if (blank(entra.tenantId)) {
            problems.add("app.portal.entra.tenant-id (APP_PORTAL_ENTRA_TENANTID) is not set");
        }
        if (blank(entra.clientId)) {
            problems.add("app.portal.entra.client-id (APP_PORTAL_ENTRA_CLIENTID) is not set");
        }
        if (blank(entra.authority)) {
            problems.add("app.portal.entra.authority is not set");
        }
        for (var duration : List.of(session.idleTimeout, session.maxAge, recentSignIn)) {
            if (duration == null || duration.isZero() || duration.isNegative()) {
                problems.add("app.portal.session.idle-timeout, session.max-age and recent-sign-in must be positive");
                break;
            }
        }
        return problems;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public List<String> getHosts() {
        return hosts;
    }

    public void setHosts(List<String> hosts) {
        this.hosts = hosts;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public Entra getEntra() {
        return entra;
    }

    public Session getSession() {
        return session;
    }

    public Duration getRecentSignIn() {
        return recentSignIn;
    }

    public void setRecentSignIn(Duration recentSignIn) {
        this.recentSignIn = recentSignIn;
    }

    /** The app registration in OptimumSCS's own tenant. */
    public static class Entra {
        private String tenantId;
        private String clientId;
        /** Entra's sign-in address; only the tests change it (their local mock issuer). */
        private String authority = "https://login.microsoftonline.com";

        /** The tenant's endpoints start here, e.g. https://login.microsoftonline.com/<tenant-id>. */
        public String base() {
            return authority.replaceAll("/+$", "") + "/" + tenantId;
        }

        public String getTenantId() {
            return tenantId;
        }

        public void setTenantId(String tenantId) {
            this.tenantId = tenantId;
        }

        public String getClientId() {
            return clientId;
        }

        public void setClientId(String clientId) {
            this.clientId = clientId;
        }

        public String getAuthority() {
            return authority;
        }

        public void setAuthority(String authority) {
            this.authority = authority;
        }
    }

    /** The operator session's limits (PortalSessionLimits). */
    public static class Session {
        private Duration idleTimeout = Duration.ofMinutes(30);
        private Duration maxAge = Duration.ofHours(8);

        public Duration getIdleTimeout() {
            return idleTimeout;
        }

        public void setIdleTimeout(Duration idleTimeout) {
            this.idleTimeout = idleTimeout;
        }

        public Duration getMaxAge() {
            return maxAge;
        }

        public void setMaxAge(Duration maxAge) {
            this.maxAge = maxAge;
        }
    }
}
