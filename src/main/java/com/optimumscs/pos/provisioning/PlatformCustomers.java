package com.optimumscs.pos.provisioning;

import com.optimumscs.pos.tenancy.CustomerStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * T1-1's changes to the platform database's customers (docs/2026-11-24-platform-database.md): register (declarative and
 * idempotent), status changes and hosts. T3-2 moved them here from the register command, which calls them, so the
 * portal and the provisioning worker change customers the same way.
 *
 * <p>Each change is one transaction under the {@value #LOCK} application lock and records a provisioning_runs row,
 * refusals included. A host or a database that belongs to another customer is refused. Nothing secret is stored: only
 * secret NAMES. Values are trusted here; the command and the portal check them first.
 */
public final class PlatformCustomers {
    public static final String LOCK = "pos-platform-register";

    /** Opens a connection to the platform database. */
    @FunctionalInterface
    public interface Connections {
        Connection open() throws SQLException;
    }

    public enum Result { SUCCEEDED, UNCHANGED, REFUSED }

    /** What a change did, with a message that never holds a secret. tenantId: null when refused. */
    public record Outcome(Result result, Long tenantId, String message) {
        static Outcome succeeded(long tenantId, String message) {
            return new Outcome(Result.SUCCEEDED, tenantId, message);
        }

        static Outcome unchanged(long tenantId, String message) {
            return new Outcome(Result.UNCHANGED, tenantId, message);
        }

        static Outcome refused(String message) {
            return new Outcome(Result.REFUSED, null, message);
        }
    }

    /** A customer as register stores it; the migration login's names together or both null (then the stored ones stay). */
    public record Registration(String slug, String name, List<String> hosts, String dbServer, int dbPort, String dbName,
                               String dbOptions, String loginSecret, String passwordSecret, boolean builtFromBaseline,
                               String collation, CustomerStatus status, String migrationLoginSecret,
                               String migrationPasswordSecret) {
    }

    private final Connections connections;
    private final Clock clock;

    public PlatformCustomers(Connections connections, Clock clock) {
        this.connections = connections;
        this.clock = clock;
    }

    public Outcome register(Registration registration, String operator) throws SQLException {
        return change(registration.slug(), "REGISTER", operator, c -> register(c, registration));
    }

    /** {@code action}: the run row's action, e.g. SUSPEND or ACTIVATE. */
    public Outcome setStatus(String slug, CustomerStatus status, String action, String operator) throws SQLException {
        return change(slug, action, operator, c -> setStatus(c, slug, status));
    }

    public Outcome addHost(String slug, String host, boolean primary, String operator) throws SQLException {
        return change(slug, "ADD_HOST", operator, c -> addHost(c, slug, host, primary));
    }

    public Outcome removeHost(String slug, String host, String operator) throws SQLException {
        return change(slug, "REMOVE_HOST", operator, c -> removeHost(c, slug, host));
    }

    // --- the changes -------------------------------------------------------------------------------------------------

    private Outcome register(Connection c, Registration r) throws SQLException {
        var existing = tenantId(c, r.slug());
        // Clashes: another customer's host or database.
        for (var host : r.hosts()) {
            var owner = hostOwner(c, host);
            if (owner != null && !owner.equals(existing)) {
                return Outcome.refused("host " + host + " belongs to customer " + slugOf(c, owner));
            }
        }
        var dbOwner = queryLong(c, "SELECT tenant_id FROM tenant_databases WHERE server_host = ? AND server_port = ? AND database_name = ?",
                r.dbServer(), r.dbPort(), r.dbName());
        if (dbOwner != null && !dbOwner.equals(existing)) {
            return Outcome.refused("database " + r.dbServer() + ":" + r.dbPort() + "/" + r.dbName() + " belongs to customer " + slugOf(c, dbOwner));
        }
        var now = Timestamp.from(clock.instant());
        if (existing == null) {
            var id = queryLong(c, "INSERT INTO tenants (slug, display_name, status, created_at, updated_at) OUTPUT INSERTED.id "
                    + "VALUES (?, ?, ?, ?, ?)", r.slug(), r.name(), r.status().name(), now, now);
            for (var i = 0; i < r.hosts().size(); i++) {
                update(c, "INSERT INTO tenant_hosts (tenant_id, host, is_primary, created_at) VALUES (?, ?, ?, ?)", id, r.hosts().get(i), i == 0, now);
            }
            insertDatabase(c, id, r, now);
            return Outcome.succeeded(id, "registered " + r.slug() + " (" + r.status() + ", " + r.hosts().size() + " host(s))");
        }
        var changes = new ArrayList<String>();
        var current = queryRow(c, "SELECT display_name, status FROM tenants WHERE id = ?", existing);
        if (!r.name().equals(current.get(0)) || !r.status().name().equals(current.get(1))) {
            update(c, "UPDATE tenants SET display_name = ?, status = ?, updated_at = ? WHERE id = ?", r.name(), r.status().name(), now, existing);
            changes.add("name/status");
        }
        var hosts = queryStrings(c, "SELECT host FROM tenant_hosts WHERE tenant_id = ? ORDER BY is_primary DESC, host", existing);
        // Ordered primary first, so the first host is the primary when there is one.
        var primary = queryLong(c, "SELECT COUNT(*) FROM tenant_hosts WHERE tenant_id = ? AND is_primary = 1", existing) > 0
                ? hosts.get(0) : null;
        if (!sameSet(hosts, r.hosts()) || !Objects.equals(primary, r.hosts().get(0))) {
            update(c, "DELETE FROM tenant_hosts WHERE tenant_id = ?", existing);
            for (var i = 0; i < r.hosts().size(); i++) {
                update(c, "INSERT INTO tenant_hosts (tenant_id, host, is_primary, created_at) VALUES (?, ?, ?, ?)", existing, r.hosts().get(i), i == 0, now);
            }
            changes.add("hosts");
        }
        var database = queryRow(c, "SELECT server_host, CAST(server_port AS varchar(10)), database_name, connection_options, login_secret_name, "
                + "password_secret_name, CAST(CAST(built_from_baseline AS int) AS varchar(1)), expected_collation, "
                + "migration_login_secret_name, migration_password_secret_name FROM tenant_databases WHERE tenant_id = ?", existing);
        if (database == null) {
            insertDatabase(c, existing, r, now);
            changes.add("database");
        } else {
            // T1-4: the migration secrets left out keep the stored ones.
            var migrationLogin = r.migrationLoginSecret() == null ? database.get(8) : r.migrationLoginSecret();
            var migrationPassword = r.migrationLoginSecret() == null ? database.get(9) : r.migrationPasswordSecret();
            var wanted = Arrays.asList(r.dbServer(), String.valueOf(r.dbPort()), r.dbName(), r.dbOptions(), r.loginSecret(),
                    r.passwordSecret(), r.builtFromBaseline() ? "1" : "0", r.collation(), migrationLogin, migrationPassword);
            if (!database.equals(wanted)) {
                update(c, "UPDATE tenant_databases SET server_host = ?, server_port = ?, database_name = ?, connection_options = ?, "
                        + "login_secret_name = ?, password_secret_name = ?, built_from_baseline = ?, expected_collation = ?, "
                        + "migration_login_secret_name = ?, migration_password_secret_name = ?, updated_at = ? "
                        + "WHERE tenant_id = ?", r.dbServer(), r.dbPort(), r.dbName(), r.dbOptions(), r.loginSecret(), r.passwordSecret(),
                        r.builtFromBaseline(), r.collation(), migrationLogin, migrationPassword, now, existing);
                changes.add("database");
            }
        }
        if (changes.isEmpty()) {
            return Outcome.unchanged(existing, r.slug() + " is already registered with these values");
        }
        if (!changes.contains("name/status")) {
            update(c, "UPDATE tenants SET updated_at = ? WHERE id = ?", now, existing);
        }
        return Outcome.succeeded(existing, "updated " + r.slug() + ": " + String.join(", ", changes));
    }

    private Outcome setStatus(Connection c, String slug, CustomerStatus status) throws SQLException {
        var id = tenantId(c, slug);
        if (id == null) {
            return Outcome.refused("no customer " + slug);
        }
        var current = queryRow(c, "SELECT status FROM tenants WHERE id = ?", id).get(0);
        if (status.name().equals(current)) {
            return Outcome.unchanged(id, slug + " is already " + status);
        }
        if (status == CustomerStatus.ACTIVE) {
            if (queryLong(c, "SELECT COUNT(*) FROM tenant_databases WHERE tenant_id = ?", id) == 0
                    || queryLong(c, "SELECT COUNT(*) FROM tenant_hosts WHERE tenant_id = ? AND is_primary = 1", id) == 0) {
                return Outcome.refused(slug + " can't be ACTIVE without a database and a primary host");
            }
        }
        update(c, "UPDATE tenants SET status = ?, updated_at = ? WHERE id = ?", status.name(), Timestamp.from(clock.instant()), id);
        return Outcome.succeeded(id, slug + ": " + current + " -> " + status);
    }

    private Outcome addHost(Connection c, String slug, String host, boolean makePrimary) throws SQLException {
        var id = tenantId(c, slug);
        if (id == null) {
            return Outcome.refused("no customer " + slug);
        }
        var owner = hostOwner(c, host);
        if (owner != null && !owner.equals(id)) {
            return Outcome.refused("host " + host + " belongs to customer " + slugOf(c, owner));
        }
        var hasPrimary = queryLong(c, "SELECT COUNT(*) FROM tenant_hosts WHERE tenant_id = ? AND is_primary = 1", id) > 0;
        var now = Timestamp.from(clock.instant());
        if (owner != null) {
            var isPrimary = queryLong(c, "SELECT COUNT(*) FROM tenant_hosts WHERE host = ? AND is_primary = 1", host) > 0;
            if (!makePrimary || isPrimary) {
                return Outcome.unchanged(id, host + " is already a host of " + slug);
            }
            update(c, "UPDATE tenant_hosts SET is_primary = 0 WHERE tenant_id = ?", id);
            update(c, "UPDATE tenant_hosts SET is_primary = 1 WHERE host = ?", host);
            update(c, "UPDATE tenants SET updated_at = ? WHERE id = ?", now, id);
            return Outcome.succeeded(id, host + " is now the primary host of " + slug);
        }
        var primary = makePrimary || !hasPrimary;
        if (primary) {
            update(c, "UPDATE tenant_hosts SET is_primary = 0 WHERE tenant_id = ?", id);
        }
        update(c, "INSERT INTO tenant_hosts (tenant_id, host, is_primary, created_at) VALUES (?, ?, ?, ?)", id, host, primary, now);
        update(c, "UPDATE tenants SET updated_at = ? WHERE id = ?", now, id);
        return Outcome.succeeded(id, "added " + host + " to " + slug + (primary ? " (primary)" : ""));
    }

    private Outcome removeHost(Connection c, String slug, String host) throws SQLException {
        var id = tenantId(c, slug);
        if (id == null) {
            return Outcome.refused("no customer " + slug);
        }
        var owner = hostOwner(c, host);
        if (owner == null || !owner.equals(id)) {
            return Outcome.refused(host + " is not a host of " + slug);
        }
        var count = queryLong(c, "SELECT COUNT(*) FROM tenant_hosts WHERE tenant_id = ?", id);
        var isPrimary = queryLong(c, "SELECT COUNT(*) FROM tenant_hosts WHERE host = ? AND is_primary = 1", host) > 0;
        if (isPrimary && count > 1) {
            return Outcome.refused(host + " is the primary host of " + slug + ": make another host primary first (add-host --primary)");
        }
        var status = queryRow(c, "SELECT status FROM tenants WHERE id = ?", id).get(0);
        if (count == 1 && CustomerStatus.ACTIVE.name().equals(status)) {
            return Outcome.refused(host + " is the only host of " + slug + ", which is ACTIVE: suspend it first");
        }
        update(c, "DELETE FROM tenant_hosts WHERE host = ?", host);
        update(c, "UPDATE tenants SET updated_at = ? WHERE id = ?", Timestamp.from(clock.instant()), id);
        return Outcome.succeeded(id, "removed " + host + " from " + slug);
    }

    // --- one change: lock, transaction, run row ----------------------------------------------------------------------

    @FunctionalInterface
    private interface Change {
        Outcome apply(Connection connection) throws SQLException;
    }

    /**
     * The change in one transaction under the lock, and its run row (SUCCEEDED, UNCHANGED, REFUSED, or FAILED before the
     * exception goes on). Another change holding the lock for 10 s: REFUSED, with no run row.
     */
    private Outcome change(String slug, String action, String operator, Change change) throws SQLException {
        var started = clock.instant();
        var who = operator == null ? null : operator.substring(0, Math.min(100, operator.length()));
        try (var c = connections.open()) {
            if (!lock(c)) {
                return Outcome.refused("another platform change is running; try again");
            }
            try {
                Outcome outcome;
                c.setAutoCommit(false);
                try {
                    outcome = change.apply(c);
                    if (outcome.result() != Result.REFUSED) {
                        var runAction = action.equals("REGISTER") && outcome.message().startsWith("updated") ? "UPDATE" : action;
                        recordRun(c, outcome.tenantId(), slug, runAction, who, started, outcome.result().name(), outcome.message());
                        c.commit();
                    } else {
                        c.rollback();
                    }
                } catch (SQLException | RuntimeException e) {
                    c.rollback();
                    c.setAutoCommit(true);
                    recordRun(c, tenantId(c, slug), slug, action, who, started, "FAILED",
                            e.getClass().getSimpleName() + (e instanceof SQLException s ? " (SQL state " + s.getSQLState() + ")" : ""));
                    throw e;
                }
                c.setAutoCommit(true);
                if (outcome.result() == Result.REFUSED) {
                    recordRun(c, outcome.tenantId(), slug, action, who, started, "REFUSED", outcome.message());
                }
                return outcome;
            } finally {
                unlock(c);
            }
        }
    }

    private void recordRun(Connection c, Long tenantId, String slug, String action, String operator, Instant started,
                           String outcome, String message) throws SQLException {
        update(c, "INSERT INTO provisioning_runs (tenant_id, tenant_slug, action, operator, started_at, finished_at, outcome, message) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", tenantId, slug, action, operator, Timestamp.from(started),
                Timestamp.from(clock.instant()), outcome, message == null ? null : message.substring(0, Math.min(1000, message.length())));
    }

    private static boolean lock(Connection c) throws SQLException {
        try (var call = c.prepareStatement("DECLARE @r INT; EXEC @r = sp_getapplock @Resource = '" + LOCK + "', @LockMode = 'Exclusive', "
                + "@LockOwner = 'Session', @LockTimeout = 10000; SELECT @r AS [result]"); var rs = call.executeQuery()) {
            return rs.next() && rs.getInt(1) >= 0;
        }
    }

    private static void unlock(Connection c) {
        try (var call = c.prepareStatement("EXEC sp_releaseapplock @Resource = '" + LOCK + "', @LockOwner = 'Session'")) {
            call.execute();
        } catch (SQLException ignored) {
            // The lock goes with the session anyway.
        }
    }

    // --- small JDBC helpers ------------------------------------------------------------------------------------------

    private static void insertDatabase(Connection c, long tenant, Registration r, Timestamp now) throws SQLException {
        update(c, "INSERT INTO tenant_databases (tenant_id, server_host, server_port, database_name, connection_options, login_secret_name, "
                        + "password_secret_name, built_from_baseline, expected_collation, migration_login_secret_name, "
                        + "migration_password_secret_name, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                tenant, r.dbServer(), r.dbPort(), r.dbName(), r.dbOptions(), r.loginSecret(), r.passwordSecret(),
                r.builtFromBaseline(), r.collation(), r.migrationLoginSecret(), r.migrationPasswordSecret(), now);
    }

    private static Long tenantId(Connection c, String slug) throws SQLException {
        return queryLong(c, "SELECT id FROM tenants WHERE slug = ?", slug);
    }

    private static Long hostOwner(Connection c, String host) throws SQLException {
        return queryLong(c, "SELECT tenant_id FROM tenant_hosts WHERE host = ?", host);
    }

    private static String slugOf(Connection c, long id) throws SQLException {
        return queryRow(c, "SELECT slug FROM tenants WHERE id = ?", id).get(0);
    }

    private static boolean sameSet(List<String> a, List<String> b) {
        return new LinkedHashSet<>(a).equals(new LinkedHashSet<>(b));
    }

    private static void update(Connection c, String sql, Object... values) throws SQLException {
        try (var st = c.prepareStatement(sql)) {
            bind(st, values);
            st.executeUpdate();
        }
    }

    private static Long queryLong(Connection c, String sql, Object... values) throws SQLException {
        try (var st = c.prepareStatement(sql)) {
            bind(st, values);
            try (var rs = st.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static List<String> queryStrings(Connection c, String sql, Object... values) throws SQLException {
        var result = new ArrayList<String>();
        for (var row : queryRows(c, sql, values)) {
            result.add(row.get(0));
        }
        return result;
    }

    /** The first row's columns as strings, or null when there is none. */
    public static List<String> queryRow(Connection c, String sql, Object... values) throws SQLException {
        var rows = queryRows(c, sql, values);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Every row's columns as strings. */
    public static List<List<String>> queryRows(Connection c, String sql, Object... values) throws SQLException {
        try (var st = c.prepareStatement(sql)) {
            bind(st, values);
            try (var rs = st.executeQuery()) {
                var rows = new ArrayList<List<String>>();
                var columns = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    var row = new ArrayList<String>(columns);
                    for (var i = 1; i <= columns; i++) {
                        row.add(rs.getString(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    private static void bind(PreparedStatement st, Object... values) throws SQLException {
        for (var i = 0; i < values.length; i++) {
            st.setObject(i + 1, values[i]);
        }
    }
}
