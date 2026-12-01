package com.optimumscs.pos.portal.customers;

import com.optimumscs.pos.auth.invite.InviteLinks;
import com.optimumscs.pos.portal.OperatorAudit;
import com.optimumscs.pos.portal.OperatorAudit.Operator;
import com.optimumscs.pos.portal.OperatorAudit.Result;
import com.optimumscs.pos.portal.PortalRefusal;
import com.optimumscs.pos.portal.RecentSignIn;
import com.optimumscs.pos.provisioning.FirstAdmins;
import com.optimumscs.pos.provisioning.PlatformCustomers;
import com.optimumscs.pos.provisioning.ProvisioningQueue;
import com.optimumscs.pos.tenancy.CustomerDirectory;
import com.optimumscs.pos.tenancy.CustomerNames;
import com.optimumscs.pos.tenancy.CustomerStatus;
import com.optimumscs.pos.tenancy.HostNames;
import com.optimumscs.pos.tenancy.PlatformDatabase;
import com.optimumscs.pos.tenancy.context.CurrentCustomer;
import com.optimumscs.pos.tenancy.context.CustomerContext;
import com.optimumscs.pos.tenancy.routing.AppSchemaVersion;
import com.optimumscs.pos.tenancy.routing.CustomerPools;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * T3-2: customer management for the vendor portal's operators (docs/2026-12-01-customer-management.md). It reads and
 * changes the platform database only, and queues work for the provisioning worker: the web app never creates a
 * database or a login. Every write, refusals included, is a row in the operators' audit log (target: the customer's
 * slug; a refusal's reason a fixed code; a suspend's or archive's own words in detail). The first admin's invite link is
 * returned once to the operator who asked for it and never stored, logged or audited.
 */
@Service
@ConditionalOnProperty(name = "app.portal.enabled", havingValue = "true")
public class PortalCustomers {
    public static final String CREATE = "CUSTOMER_CREATE";
    public static final String SUSPEND = "CUSTOMER_SUSPEND";
    public static final String REACTIVATE = "CUSTOMER_REACTIVATE";
    public static final String ARCHIVE = "CUSTOMER_ARCHIVE";
    public static final String UPDATE_DATABASE = "CUSTOMER_UPDATE_DATABASE";
    public static final String RETRY = "CUSTOMER_RETRY";
    public static final String FIRST_ADMIN_INVITE = "FIRST_ADMIN_INVITE";

    /** T1-1's slug rule, and no "--" (a secret name can't have one: &lt;slug&gt;-db-password). */
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{1,38}[a-z0-9]");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final String SUMMARY = """
            SELECT t.id, t.slug, t.display_name, t.status,
                   (SELECT TOP (1) h.host FROM tenant_hosts h WHERE h.tenant_id = t.id ORDER BY h.is_primary DESC, h.host) AS host,
                   CASE WHEN d.tenant_id IS NULL THEN 0 ELSE 1 END AS has_database, d.last_migrated_version,
                   r.action AS run_action, r.outcome AS run_outcome, r.started_at AS run_at, r.message AS run_message,
                   q.id AS request_id, q.kind AS request_kind, q.state AS request_state, q.stage AS request_stage
            FROM tenants t
            LEFT JOIN tenant_databases d ON d.tenant_id = t.id
            OUTER APPLY (SELECT TOP (1) action, outcome, started_at, message FROM provisioning_runs WHERE tenant_id = t.id ORDER BY id DESC) r
            OUTER APPLY (SELECT TOP (1) id, kind, state, stage FROM provisioning_requests WHERE tenant_id = t.id
                         AND state IN ('QUEUED', 'RUNNING')) q
            """;

    public record LastRun(String action, String outcome, Instant at, String message) {
    }

    public record OpenRequest(long id, String kind, String state, String stage) {
    }

    public record Progress(int done, int total) {
    }

    public record Summary(String slug, String name, String status, String address, String schemaVersion, String appSchemaVersion,
                          LastRun lastRun, OpenRequest openRequest, Progress checklist) {
    }

    public record RequestRow(long id, String kind, String state, String stage, String requestedBy, Instant requestedAt,
                             Instant finishedAt, int attempts, String message) {
    }

    public record RunRow(long id, String action, String outcome, String operator, Instant startedAt, Instant finishedAt,
                         String message, Long requestId) {
    }

    public record Detail(Summary customer, OnboardingChecklist.Checklist checklist, List<RequestRow> requests, List<RunRow> runs) {
    }

    public record Accepted(String slug, String status, long requestId) {
    }

    public record Invite(String link, Instant expiresAt) {
    }

    private record Row(long id, String slug, String name, String status, String host, boolean hasDatabase, String version,
                       LastRun lastRun, OpenRequest openRequest) {
    }

    private final JdbcTemplate platform;
    private final ProvisioningQueue queue;
    private final PlatformCustomers customers;
    private final CustomerDirectory directory;
    private final CustomerPools pools;
    private final OperatorAudit audit;
    private final RecentSignIn recentSignIn;
    private final OnboardingChecklist checklist;
    private final DataSource customerDatabase;
    private final Clock clock;
    private final String baseDomain;
    private final String portSuffix;

    public PortalCustomers(PlatformDatabase platformDatabase, CustomerDirectory directory, CustomerPools pools, OperatorAudit audit,
                           RecentSignIn recentSignIn, OnboardingChecklist checklist, DataSource customerDatabase, Clock clock,
                           @Value("${app.customers.base-domain:pos.localhost}") String baseDomain,
                           @Value("${app.customers.public-port-suffix:}") String portSuffix) {
        this.platform = platformDatabase.jdbc();
        this.queue = new ProvisioningQueue(platform, clock);
        this.customers = new PlatformCustomers(() -> platform.getDataSource().getConnection(), clock);
        this.directory = directory;
        this.pools = pools;
        this.audit = audit;
        this.recentSignIn = recentSignIn;
        this.checklist = checklist;
        this.customerDatabase = customerDatabase;
        this.clock = clock;
        this.baseDomain = HostNames.normalise(baseDomain)
                .orElseThrow(() -> new IllegalStateException("app.customers.base-domain is not a host name"));
        if (!portSuffix.isEmpty() && !portSuffix.matches(":[0-9]{1,5}")) {
            throw new IllegalStateException("app.customers.public-port-suffix must be empty or :<port>");
        }
        this.portSuffix = portSuffix;
    }

    // --- reads ---------------------------------------------------------------------------------------------------------

    public List<Summary> list() {
        return platform.query(SUMMARY + " ORDER BY t.slug", (rs, n) -> row(rs)).stream().map(this::summary).toList();
    }

    public Detail detail(String slug) {
        var row = find(slug);
        var requests = platform.query("SELECT TOP (20) id, kind, state, stage, requested_by, requested_at, finished_at, attempts, message "
                + "FROM provisioning_requests WHERE tenant_id = ? ORDER BY id DESC", (rs, n) -> new RequestRow(rs.getLong("id"),
                rs.getString("kind"), rs.getString("state"), rs.getString("stage"), rs.getString("requested_by"),
                instant(rs, "requested_at"), instant(rs, "finished_at"), rs.getInt("attempts"), rs.getString("message")), row.id());
        var runs = platform.query("SELECT TOP (50) id, action, outcome, operator, started_at, finished_at, message, request_id "
                + "FROM provisioning_runs WHERE tenant_id = ? ORDER BY id DESC", (rs, n) -> new RunRow(rs.getLong("id"),
                rs.getString("action"), rs.getString("outcome"), rs.getString("operator"), instant(rs, "started_at"),
                instant(rs, "finished_at"), rs.getString("message"), (Long) rs.getObject("request_id", Long.class)), row.id());
        return new Detail(summary(row), checklist.of(row.id(), row.slug(), row.status(), row.hasDatabase(), row.version()), requests, runs);
    }

    // --- writes --------------------------------------------------------------------------------------------------------

    /** A new customer: PROVISIONING at &lt;slug&gt;.&lt;base domain&gt;, and a PROVISION request for the worker. */
    public Accepted create(OidcUser operator, String slug, String name, String firstAdminEmail, String firstAdminName) {
        var who = OperatorIdentity.of(operator);
        var target = slug == null ? null : slug.trim();
        try {
            if (target == null || !SLUG.matcher(target).matches() || target.contains("--")) {
                throw refusal(HttpStatus.BAD_REQUEST, "INVALID_SLUG", "The customer's name in its address must be 3-40 lower-case "
                        + "letters, digits and single hyphens, starting and ending with a letter or digit.");
            }
            if (CustomerNames.isReserved(target)) {
                throw refusal(HttpStatus.BAD_REQUEST, "RESERVED_SLUG", "'" + target + "' is reserved for the platform's own addresses.");
            }
            var displayName = name == null ? "" : name.trim();
            if (displayName.isEmpty() || displayName.length() > 200) {
                throw refusal(HttpStatus.BAD_REQUEST, "INVALID_NAME", "The customer's name is required (at most 200 characters).");
            }
            var email = firstAdminEmail == null ? "" : firstAdminEmail.trim().toLowerCase(Locale.ROOT);
            if (!EMAIL.matcher(email).matches() || email.length() > 255) {
                throw refusal(HttpStatus.BAD_REQUEST, "INVALID_FIRST_ADMIN_EMAIL", "The first admin's email must be a valid email address.");
            }
            var adminName = firstAdminName == null ? "" : firstAdminName.trim();
            if (adminName.isEmpty() || adminName.length() > 255) {
                throw refusal(HttpStatus.BAD_REQUEST, "INVALID_FIRST_ADMIN_NAME", "The first admin's name is required (at most 255 characters).");
            }
            var host = target + "." + baseDomain;
            long requestId = transaction().execute(status -> {
                var now = Timestamp.from(clock.instant());
                long id;
                try {
                    id = platform.queryForObject("INSERT INTO tenants (slug, display_name, status, created_at, updated_at) OUTPUT INSERTED.id "
                            + "VALUES (?, ?, 'PROVISIONING', ?, ?)", Long.class, target, displayName, now, now);
                } catch (DuplicateKeyException e) {
                    throw refusal(HttpStatus.CONFLICT, "SLUG_TAKEN", "There is already a customer called '" + target + "'.");
                }
                try {
                    platform.update("INSERT INTO tenant_hosts (tenant_id, host, is_primary, created_at) VALUES (?, ?, 1, ?)", id, host, now);
                } catch (DuplicateKeyException e) {
                    throw refusal(HttpStatus.CONFLICT, "ADDRESS_TAKEN", "The address " + host + " belongs to another customer.");
                }
                platform.update("INSERT INTO provisioning_runs (tenant_id, tenant_slug, action, operator, started_at, finished_at, outcome, message) "
                        + "VALUES (?, ?, 'CREATE', ?, ?, ?, 'SUCCEEDED', ?)", id, target, who.label(), now, now,
                        "created PROVISIONING at " + host + "; provisioning queued");
                return queue.enqueue(id, ProvisioningQueue.Kind.PROVISION, who.label(), adminName, email);
            });
            audit.record(who.operator(), CREATE, target, Result.SUCCEEDED, null);
            return new Accepted(target, CustomerStatus.PROVISIONING.name(), requestId);
        } catch (PortalRefusal e) {
            audit.record(who.operator(), CREATE, target, Result.REFUSED, e.code());
            throw e;
        }
    }

    public Summary suspend(OidcUser operator, String slug, String reason) {
        return changeStatus(operator, slug, reason, SUSPEND, CustomerStatus.SUSPENDED,
                Set.of(CustomerStatus.ACTIVE, CustomerStatus.MIGRATION_FAILED), false);
    }

    public Summary reactivate(OidcUser operator, String slug) {
        return changeStatus(operator, slug, null, REACTIVATE, CustomerStatus.ACTIVE, Set.of(CustomerStatus.SUSPENDED), false);
    }

    /** Needs a recent sign-in. Archived is final in T3; the data is kept. */
    public Summary archive(OidcUser operator, String slug, String reason) {
        return changeStatus(operator, slug, reason, ARCHIVE, CustomerStatus.ARCHIVED,
                Set.of(CustomerStatus.PROVISIONING, CustomerStatus.ACTIVE, CustomerStatus.SUSPENDED, CustomerStatus.MIGRATION_FAILED), true);
    }

    /** T1-4's update of the customer's database, run by the worker. */
    public Accepted updateDatabase(OidcUser operator, String slug) {
        var who = OperatorIdentity.of(operator);
        try {
            var row = find(slug);
            requireStatus(row, Set.of(CustomerStatus.ACTIVE, CustomerStatus.MIGRATION_FAILED, CustomerStatus.SUSPENDED));
            if (!row.hasDatabase()) {
                throw refusal(HttpStatus.CONFLICT, "NO_DATABASE", slug + " has no database yet.");
            }
            var id = enqueue(row, ProvisioningQueue.Kind.MIGRATE, who, null, null);
            audit.record(who.operator(), UPDATE_DATABASE, slug, Result.SUCCEEDED, null);
            return new Accepted(row.slug(), row.status(), id);
        } catch (PortalRefusal e) {
            audit.record(who.operator(), UPDATE_DATABASE, slug, Result.REFUSED, e.code());
            throw e;
        }
    }

    /** Provisioning again after a failure: every stage runs again, the ones done before change nothing. */
    public Accepted retry(OidcUser operator, String slug) {
        var who = OperatorIdentity.of(operator);
        try {
            var row = find(slug);
            requireStatus(row, Set.of(CustomerStatus.PROVISIONING));
            var failed = platform.query("SELECT TOP (1) state, first_admin_name, first_admin_email FROM provisioning_requests "
                    + "WHERE tenant_id = ? AND kind = 'PROVISION' ORDER BY id DESC", (rs, n) -> new String[]{rs.getString(1),
                    rs.getString(2), rs.getString(3)}, row.id());
            if (failed.isEmpty() || !"FAILED".equals(failed.get(0)[0])) {
                throw refusal(HttpStatus.CONFLICT, "NOTHING_TO_RETRY", "Provisioning " + slug + " hasn't failed.");
            }
            var id = enqueue(row, ProvisioningQueue.Kind.PROVISION, who, failed.get(0)[1], failed.get(0)[2]);
            audit.record(who.operator(), RETRY, slug, Result.SUCCEEDED, null);
            return new Accepted(row.slug(), row.status(), id);
        } catch (PortalRefusal e) {
            audit.record(who.operator(), RETRY, slug, Result.REFUSED, e.code());
            throw e;
        }
    }

    /**
     * A new link for the customer's first admin (their earlier one revoked), returned once: it is never stored (only its
     * hash, in the customer's database), logged or audited.
     */
    public Invite firstAdminInvite(OidcUser operator, String slug) {
        var who = OperatorIdentity.of(operator);
        try {
            var row = find(slug);
            requireStatus(row, Set.of(CustomerStatus.ACTIVE));
            var issued = CustomerContext.callAs(new CurrentCustomer(row.id(), row.slug()), () -> {
                try (var connection = customerDatabase.getConnection()) {
                    try (var st = connection.prepareStatement("SELECT COUNT(*) FROM [users] WHERE [role] = 'ADMIN' AND [active] = 1 "
                            + "AND [is_demo] = 0 AND [password] IS NOT NULL"); var rs = st.executeQuery()) {
                        if (rs.next() && rs.getInt(1) > 0) {
                            throw new FirstAdmins.RefusedException("an admin has set up their sign-in");
                        }
                    }
                    String name = null;
                    String email = null;
                    try (var st = connection.prepareStatement("SELECT TOP (1) [name], [email] FROM [users] WHERE [role] = 'ADMIN' "
                            + "AND [active] = 1 AND [is_demo] = 0 AND [password] IS NULL ORDER BY [id]"); var rs = st.executeQuery()) {
                        if (rs.next()) {
                            name = rs.getString(1);
                            email = rs.getString(2);
                        }
                    }
                    if (email == null) {
                        throw refusal(HttpStatus.CONFLICT, "NO_FIRST_ADMIN", slug + " has no first admin waiting to set up their sign-in.");
                    }
                    return FirstAdmins.create(connection, clock, name, email, false, null, true);
                } catch (FirstAdmins.RefusedException e) {
                    throw refusal(HttpStatus.CONFLICT, "FIRST_ADMIN_SET_UP", "An admin of " + slug + " has already set up their sign-in: "
                            + "they add more admins from the staff screen.");
                } catch (SQLException e) {
                    throw new IllegalStateException("the customer's database: SQL state " + e.getSQLState(), e);
                }
            });
            checklist.forget(row.id(), row.slug());
            audit.record(who.operator(), FIRST_ADMIN_INVITE, slug, Result.SUCCEEDED, null);
            var base = InviteLinks.normalizeBase("https://" + row.host() + portSuffix, "the customer's address");
            return new Invite(InviteLinks.link(base, issued.token()), issued.expiresAt().toInstant(ZoneOffset.UTC));
        } catch (PortalRefusal e) {
            audit.record(who.operator(), FIRST_ADMIN_INVITE, slug, Result.REFUSED, e.code());
            throw e;
        }
    }

    // --- helpers ---------------------------------------------------------------------------------------------------------

    private Summary changeStatus(OidcUser operator, String slug, String reason, String action, CustomerStatus to,
                                 Set<CustomerStatus> from, boolean recentSignInNeeded) {
        var who = OperatorIdentity.of(operator);
        var detail = reason == null ? null : reason.trim();
        try {
            if (recentSignInNeeded) {
                try {
                    recentSignIn.require(operator);
                } catch (RecentSignIn.RecentSignInRequiredException e) {
                    audit.record(who.operator(), action, slug, Result.REFUSED, RecentSignIn.CODE);
                    throw e;
                }
            }
            if (to != CustomerStatus.ACTIVE && (detail == null || detail.isEmpty() || detail.length() > 500)) {
                throw refusal(HttpStatus.BAD_REQUEST, "INVALID_REASON", "A reason is required (at most 500 characters).");
            }
            var row = find(slug);
            requireStatus(row, from);
            if (row.openRequest() != null) {
                throw refusal(HttpStatus.CONFLICT, "REQUEST_OPEN", "The worker has a " + row.openRequest().kind() + " request for "
                        + slug + " in hand; try again when it has finished.");
            }
            PlatformCustomers.Outcome outcome;
            try {
                outcome = customers.setStatus(row.slug(), to, action.substring("CUSTOMER_".length()), who.label());
            } catch (SQLException e) {
                throw new IllegalStateException("the platform database: SQL state " + e.getSQLState(), e);
            }
            if (outcome.result() == PlatformCustomers.Result.REFUSED) {
                throw refusal(HttpStatus.CONFLICT, "REFUSED", outcome.message());
            }
            // This instance at once; the others within the directory's refresh time (app.tenancy.directory-cache-ttl).
            directory.refresh();
            pools.sweep();
            checklist.forget(row.id(), row.slug());
            audit.record(who.operator(), action, slug, Result.SUCCEEDED, null, detail);
            return summary(find(slug));
        } catch (PortalRefusal e) {
            audit.record(who.operator(), action, slug, Result.REFUSED, e.code(), detail);
            throw e;
        }
    }

    private long enqueue(Row row, ProvisioningQueue.Kind kind, OperatorIdentity who, String adminName, String adminEmail) {
        try {
            return queue.enqueue(row.id(), kind, who.label(), adminName, adminEmail);
        } catch (DuplicateKeyException e) {
            throw refusal(HttpStatus.CONFLICT, "REQUEST_OPEN", "The worker already has a request for " + row.slug() + " in hand.");
        }
    }

    private static void requireStatus(Row row, Set<CustomerStatus> allowed) {
        if (!allowed.contains(CustomerStatus.valueOf(row.status()))) {
            throw refusal(HttpStatus.CONFLICT, "WRONG_STATUS", row.slug() + " is " + row.status() + ".");
        }
    }

    private Row find(String slug) {
        var rows = slug == null ? List.<Row>of() : platform.query(SUMMARY + " WHERE t.slug = ?", (rs, n) -> row(rs), slug);
        if (rows.isEmpty()) {
            throw refusal(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "There is no customer '" + slug + "'.");
        }
        return rows.get(0);
    }

    private Summary summary(Row row) {
        var list = checklist.of(row.id(), row.slug(), row.status(), row.hasDatabase(), row.version());
        return new Summary(row.slug(), row.name(), row.status(), row.host(), row.version(), AppSchemaVersion.latest().getVersion(),
                row.lastRun(), row.openRequest(), new Progress(list.done(), list.total()));
    }

    private static Row row(ResultSet rs) throws SQLException {
        var lastRun = rs.getString("run_action") == null ? null : new LastRun(rs.getString("run_action"), rs.getString("run_outcome"),
                instant(rs, "run_at"), rs.getString("run_message"));
        var open = rs.getObject("request_id") == null ? null : new OpenRequest(rs.getLong("request_id"), rs.getString("request_kind"),
                rs.getString("request_state"), rs.getString("request_stage"));
        return new Row(rs.getLong("id"), rs.getString("slug"), rs.getString("display_name"), rs.getString("status"),
                rs.getString("host"), rs.getInt("has_database") == 1, rs.getString("last_migrated_version"), lastRun, open);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private TransactionTemplate transaction() {
        return new TransactionTemplate(new DataSourceTransactionManager(platform.getDataSource()));
    }

    private static PortalRefusal refusal(HttpStatus status, String code, String message) {
        return new PortalRefusal(status, code, message);
    }

    /** The operator for the audit, and as the run rows and requests name them (their email, else their name). */
    private record OperatorIdentity(Operator operator, String label) {
        static OperatorIdentity of(OidcUser user) {
            var operator = com.optimumscs.pos.portal.PortalOperators.identity(user);
            var label = operator.email() != null ? operator.email() : operator.name();
            return new OperatorIdentity(operator, label == null ? null : label.substring(0, Math.min(100, label.length())));
        }
    }
}
