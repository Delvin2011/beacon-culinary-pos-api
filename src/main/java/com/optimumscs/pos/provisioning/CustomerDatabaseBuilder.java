package com.optimumscs.pos.provisioning;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * T0-7's new customer database (docs/2026-11-22-new-customer-database.md): an EMPTY database brought to the current
 * schema with the B{N} baseline (no demo data, only the required reference rows) and every migration after it, and
 * optionally the starter template. T3-2 moved it here from the new-database command, which calls it, so the provisioning worker
 * builds databases the same way.
 *
 * <p>Refuses a database that isn't empty, or whose collation isn't the expected one. With {@code resume} (the worker
 * running a stage again), a database that already has a baseline history is continued instead: Flyway applies only what
 * is pending, and the starter adds only missing rows. Nothing here prints or logs, and no message holds a credential.
 */
public final class CustomerDatabaseBuilder {
    /** A database built from the baseline: the migrations and the baselines. */
    public static final String[] LOCATIONS = {"classpath:db/migration", "classpath:db/baseline"};
    /** A database with every migration from V1 (the first customer's database, dev, test). */
    public static final String FULL_HISTORY = "classpath:db/migration";
    /** The collation every new customer database must have: Azure SQL's default. */
    public static final String DEFAULT_COLLATION = "SQL_Latin1_General_CP1_CI_AS";
    static final String STARTER = "db/starter/starter.sql";

    /** What was built: the schema version now, the migrations applied by this call, and whether it continued a build. */
    public record Built(String version, int migrationsApplied, boolean resumed) {
    }

    /** The database can't be built as asked (not empty, another collation). The message names no credential. */
    public static final class RefusedException extends Exception {
        public RefusedException(String message) {
            super(message);
        }
    }

    private CustomerDatabaseBuilder() {
    }

    /** {@code expectedCollation}: null or blank for {@link #DEFAULT_COLLATION}. */
    public static Built build(String url, String username, String password, String expectedCollation, boolean starter,
                              boolean resume) throws SQLException, IOException, RefusedException {
        var collation = expectedCollation == null || expectedCollation.isBlank() ? DEFAULT_COLLATION : expectedCollation.trim();
        var resumed = false;
        try (var connection = DriverManager.getConnection(url, username, password)) {
            var found = existingObjects(connection);
            if (found > 0) {
                if (!resume) {
                    throw new RefusedException("the database isn't empty (" + found + " tables). This command only sets up a new, "
                            + "empty database; existing databases are migrated by the app.");
                }
                if (!builtFromBaseline(connection)) {
                    throw new RefusedException("the database has " + found + " tables but no baseline history, so it wasn't built "
                            + "from the baseline; it is not continued");
                }
                resumed = true;
            }
            var actual = collation(connection);
            if (!collation.equalsIgnoreCase(actual)) {
                throw new RefusedException("the database's collation is " + actual + "; new customer databases use " + collation
                        + ". A database's collation can't be changed once it has data: drop this empty database and "
                        + "create it with COLLATE " + collation + " (docs/2026-11-22-new-customer-database.md, section 2).");
            }
        }
        var flyway = QuietFlyway.configure(url, username, password, LOCATIONS).load();
        var result = flyway.migrate();
        if (starter) {
            try (var connection = DriverManager.getConnection(url, username, password)) {
                applyStarter(connection);
            }
        }
        var current = flyway.info().current();
        return new Built(current == null ? null : current.getVersion().getVersion(), result.migrationsExecuted, resumed);
    }

    /** User tables in dbo, the Flyway history included. */
    public static int existingObjects(Connection connection) throws SQLException {
        try (var st = connection.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM sys.tables WHERE SCHEMA_NAME(schema_id) = 'dbo' AND is_ms_shipped = 0")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    /** The database's default collation. */
    public static String collation(Connection connection) throws SQLException {
        try (var st = connection.createStatement();
             var rs = st.executeQuery("SELECT CAST(DATABASEPROPERTYEX(DB_NAME(), 'Collation') AS nvarchar(128))")) {
            rs.next();
            return rs.getString(1);
        }
    }

    /** Runs the starter script as one batch (it manages its own transaction, and adds only missing rows). */
    public static void applyStarter(Connection connection) throws IOException, SQLException {
        try (var in = CustomerDatabaseBuilder.class.getClassLoader().getResourceAsStream(STARTER)) {
            if (in == null) {
                throw new IOException(STARTER + " not found in the application jar");
            }
            var sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            try (var st = connection.createStatement()) {
                st.execute(sql);
            }
        }
    }

    /** A successful baseline row in the Flyway history: this database was started from the baseline. */
    private static boolean builtFromBaseline(Connection connection) throws SQLException {
        try (var st = connection.createStatement();
             var rs = st.executeQuery("SELECT CASE WHEN OBJECT_ID('dbo.flyway_schema_history') IS NULL THEN 0 ELSE 1 END")) {
            rs.next();
            if (rs.getInt(1) == 0) {
                return false;
            }
        }
        try (var st = connection.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM [flyway_schema_history] WHERE [type] = 'SQL_BASELINE' AND [success] = 1")) {
            rs.next();
            return rs.getInt(1) > 0;
        }
    }
}
