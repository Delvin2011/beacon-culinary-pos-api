package com.optimumscs.pos.provisioning;

import com.optimumscs.pos.tenancy.Customer;
import com.optimumscs.pos.tenancy.secrets.MissingSecretException;
import com.optimumscs.pos.tenancy.secrets.SecretResolver;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * T1-4's update of one customer database with the customer migrations (docs/2026-11-26-customer-migrations.md).
 * T3-2 moved it here from the migration command, which calls it for each customer, so the provisioning worker updates a
 * customer the same way.
 *
 * <p>Each update: a provisioning_runs row (MIGRATE); the collation checked; Flyway with T0-7's settings
 * ({@code db/migration}, plus {@code db/baseline} for a database built from it) logged in as the customer's MIGRATION
 * login (secret names from the platform database, values from {@link SecretResolver}). Success fills
 * last_migrated_version and a MIGRATION_FAILED customer becomes ACTIVE; a failure makes an ACTIVE customer
 * MIGRATION_FAILED. A customer with no migration login registered, or a missing secret, is REFUSED (nothing changed).
 * No result, row or message holds a password, a login or a URL with credentials.
 */
public final class CustomerMigrator {
    public static final String ACTION = "MIGRATE";

    /** One customer's update: versions before and after, the outcome and a message that is never a secret. */
    public record Result(String slug, String from, String to, String outcome, Duration took, String message) {
        /** FAILED or REFUSED: the customer wasn't updated. */
        public boolean notUpdated() {
            return outcome.equals("FAILED") || outcome.equals("REFUSED");
        }
    }

    private record Login(String username, String password) {
    }

    private final SecretResolver secrets;
    private final Clock clock;
    private final String operator;
    private final List<String> extraLocations;

    /** {@code extraLocations}: tests only (a test-only migration). */
    public CustomerMigrator(SecretResolver secrets, Clock clock, String operator, List<String> extraLocations) {
        this.secrets = secrets;
        this.clock = clock;
        this.operator = operator == null ? null : operator.substring(0, Math.min(100, operator.length()));
        this.extraLocations = List.copyOf(extraLocations);
    }

    /** One customer: a run row, the collation, Flyway, then the customer's status and last version. */
    public Result migrate(JdbcTemplate platform, Customer customer) {
        var started = clock.instant();
        var runId = platform.queryForObject("INSERT INTO provisioning_runs (tenant_id, tenant_slug, action, operator, started_at, outcome) "
                + "OUTPUT INSERTED.id VALUES (?, ?, ?, ?, ?, 'RUNNING')", Long.class, customer.id(), customer.slug(), ACTION, operator,
                Timestamp.from(started));
        String from = "-";
        Login login = null;
        Result result;
        try {
            var refusal = refusal(customer);
            if (refusal != null) {
                result = new Result(customer.slug(), "-", "-", "REFUSED", Duration.between(started, clock.instant()), refusal);
            } else {
                login = login(customer);
                var database = customer.database();
                checkCollation(database, login);
                var flyway = flyway(database, login);
                from = version(flyway.info().current());
                var applied = flyway.migrate();
                // The database's own version now: with a second copy taking turns, it may have applied later ones.
                var to = version(flyway.info().current());
                var outcome = applied.migrationsExecuted > 0 ? "SUCCEEDED" : "UNCHANGED";
                var now = Timestamp.from(clock.instant());
                recordVersion(platform, customer.id(), to, now);
                var back = platform.update("UPDATE tenants SET status = 'ACTIVE', updated_at = ? WHERE id = ? AND status = 'MIGRATION_FAILED'",
                        now, customer.id()) > 0;
                result = new Result(customer.slug(), from, to, outcome, Duration.between(started, clock.instant()),
                        applied.migrationsExecuted + " migration(s) applied" + (back ? "; MIGRATION_FAILED -> ACTIVE" : ""));
            }
        } catch (MissingSecretException e) {
            result = new Result(customer.slug(), from, "-", "REFUSED", Duration.between(started, clock.instant()), e.getMessage());
        } catch (Exception e) {
            var now = Timestamp.from(clock.instant());
            var failed = platform.update("UPDATE tenants SET status = 'MIGRATION_FAILED', updated_at = ? WHERE id = ? AND status = 'ACTIVE'",
                    now, customer.id()) > 0;
            result = new Result(customer.slug(), from, "-", "FAILED", Duration.between(started, clock.instant()),
                    oneLine(e, login, customer.database()) + (failed ? "; ACTIVE -> MIGRATION_FAILED" : ""));
        }
        platform.update("UPDATE provisioning_runs SET finished_at = ?, outcome = ?, message = ? WHERE id = ?",
                Timestamp.from(clock.instant()), result.outcome(), cut(result.message(), 1000), runId);
        return result;
    }

    /** What would be applied; nothing written anywhere (--dry-run). */
    public Result preview(Customer customer) {
        var started = clock.instant();
        Login login = null;
        try {
            var refusal = refusal(customer);
            if (refusal != null) {
                return new Result(customer.slug(), "-", "-", "REFUSED", Duration.between(started, clock.instant()), refusal);
            }
            login = login(customer);
            checkCollation(customer.database(), login);
            var info = flyway(customer.database(), login).info();
            var from = version(info.current());
            var pending = info.pending();
            var to = pending.length == 0 ? from : version(pending[pending.length - 1]);
            return new Result(customer.slug(), from, to, pending.length == 0 ? "UP TO DATE" : "WOULD APPLY",
                    Duration.between(started, clock.instant()), pending.length + " migration(s) pending");
        } catch (MissingSecretException e) {
            return new Result(customer.slug(), "-", "-", "REFUSED", Duration.between(started, clock.instant()), e.getMessage());
        } catch (Exception e) {
            return new Result(customer.slug(), "-", "-", "FAILED", Duration.between(started, clock.instant()),
                    oneLine(e, login, customer.database()));
        }
    }

    /**
     * Records the version reached, never an older one than recorded: two copies take turns on Flyway's lock per
     * migration, so the one that finishes last may have seen fewer migrations. Under an update lock on the row.
     */
    private static void recordVersion(JdbcTemplate platform, long tenantId, String version, Timestamp now) {
        if (version.startsWith("none")) {
            return;
        }
        new TransactionTemplate(new DataSourceTransactionManager(platform.getDataSource())).executeWithoutResult(status -> {
            var recorded = platform.queryForObject("SELECT last_migrated_version FROM tenant_databases WITH (UPDLOCK, HOLDLOCK) "
                    + "WHERE tenant_id = ?", String.class, tenantId);
            if (recorded == null || MigrationVersion.fromVersion(version).compareTo(MigrationVersion.fromVersion(recorded)) >= 0) {
                platform.update("UPDATE tenant_databases SET last_migrated_version = ?, last_migrated_at = ?, updated_at = ? "
                        + "WHERE tenant_id = ?", version, now, now, tenantId);
            }
        });
    }

    private static String refusal(Customer customer) {
        var database = customer.database();
        if (database == null || database.databaseName() == null) {
            return "no database registered";
        }
        if (database.migrationLoginSecretName() == null || database.migrationPasswordSecretName() == null) {
            return "no migration login registered (register it with --migration-login-secret ... --migration-password-secret ...)";
        }
        return null;
    }

    /** The migration login, resolved now and used only for this customer's connections. */
    private Login login(Customer customer) {
        return new Login(secrets.resolve(customer.database().migrationLoginSecretName()),
                secrets.resolve(customer.database().migrationPasswordSecretName()));
    }

    private static void checkCollation(Customer.DatabaseLocation database, Login login) throws SQLException {
        try (var connection = DriverManager.getConnection(jdbcUrl(database), login.username(), login.password())) {
            var actual = CustomerDatabaseBuilder.collation(connection);
            if (actual == null || !actual.equalsIgnoreCase(database.expectedCollation())) {
                throw new IllegalStateException("the database's collation is " + actual + ", expected " + database.expectedCollation()
                        + "; not migrated");
            }
        }
    }

    /** T0-7's settings: db/migration, plus db/baseline for a database built from it. */
    private Flyway flyway(Customer.DatabaseLocation database, Login login) {
        var locations = Stream.concat(
                (database.builtFromBaseline() ? Stream.of(CustomerDatabaseBuilder.LOCATIONS) : Stream.of(CustomerDatabaseBuilder.FULL_HISTORY)),
                extraLocations.stream()).toArray(String[]::new);
        return QuietFlyway.configure(jdbcUrl(database), login.username(), login.password(), locations).load();
    }

    /** As the app's customer pools build it: no credentials in the URL. */
    public static String jdbcUrl(Customer.DatabaseLocation database) {
        var url = new StringBuilder("jdbc:sqlserver://").append(database.serverHost()).append(':').append(database.serverPort())
                .append(";databaseName={").append(database.databaseName().replace("}", "}}")).append('}');
        if (database.connectionOptions() != null && !database.connectionOptions().isBlank()) {
            url.append(';').append(database.connectionOptions().trim());
        }
        return url.toString();
    }

    private static String version(MigrationInfo info) {
        return info == null || info.getVersion() == null ? "none" : info.getVersion().getVersion();
    }

    /** An error with no login or database involved, as one short line. */
    public static String oneLine(Exception e) {
        return oneLine(e, null, null);
    }

    /**
     * An error as one short line with nothing secret: the login and password are blanked if a driver message repeats
     * them, and the database URL is never part of it.
     */
    private static String oneLine(Exception e, Login login, Customer.DatabaseLocation database) {
        var text = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        text = text.replaceAll("\\s+", " ").trim();
        if (login != null) {
            if (login.password() != null && !login.password().isEmpty()) {
                text = text.replace(login.password(), "[password]");
            }
            if (login.username() != null && !login.username().isEmpty()) {
                text = text.replaceAll("(?<![A-Za-z0-9_])" + Pattern.quote(login.username()) + "(?![A-Za-z0-9_])", "[login]");
            }
        }
        if (database != null) {
            text = text.replace(jdbcUrl(database), "[database]");
        }
        return cut(text, 1000);
    }

    public static String cut(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
