package com.optimumscs.pos.ops;

import com.optimumscs.pos.provisioning.CustomerDatabaseBuilder;
import org.flywaydb.core.api.FlywayException;

import java.io.IOException;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;

/**
 * T0-7: the operator's new-database command (docs/2026-11-22-new-customer-database.md).
 *
 * <p>Brings an EMPTY customer database to the current schema: the B{N} baseline (no demo data, only the
 * required reference rows), every migration after it, and, with {@code --starter}, the optional starter
 * template. Then the operator runs {@link FirstAdminCommand}. Plain Java with no Spring and no logger (Flyway's
 * own logging is switched off), so nothing about the database reaches a log; the summary goes to this
 * terminal. It is one of the files allowed to print to the console (NoConsolePrintingTest). T3-2: the work itself is
 * {@link CustomerDatabaseBuilder}, which the provisioning worker calls too.
 *
 * <pre>
 * java -cp app.jar -Dloader.main=com.optimumscs.pos.ops.NewDatabaseCommand \
 *      org.springframework.boot.loader.launch.PropertiesLauncher [--starter] [--collation NAME]
 * </pre>
 *
 * <p>Database: SPRING_DATASOURCE_URL, SPRING_DATASOURCE_USERNAME, SPRING_DATASOURCE_PASSWORD from the
 * environment, never printed. Refuses a database that already has tables or migration history: existing
 * databases are migrated by the app as usual.
 *
 * <p>Also refuses a database whose collation isn't the expected one, so every customer database sorts and
 * compares text alike: {@value #DEFAULT_COLLATION} (Azure SQL's default), or NEW_DATABASE_COLLATION, or
 * {@code --collation NAME}. A database's collation can't be changed once it has data; create it with the right
 * one (docs/2026-11-22-new-customer-database.md, section 2).
 *
 * <p>Exit codes: 0 done, 2 usage, 3 refused (not empty, or another collation), 4 failed.
 */
public final class NewDatabaseCommand {
    public static final int OK = 0;
    public static final int USAGE = 2;
    public static final int REFUSED = 3;
    public static final int FAILED = 4;

    /** The collation every new customer database must have: Azure SQL's default. */
    public static final String DEFAULT_COLLATION = CustomerDatabaseBuilder.DEFAULT_COLLATION;

    private static final String USAGE_TEXT = """
            Usage: [--starter] [--collation NAME]
            Database from SPRING_DATASOURCE_URL, SPRING_DATASOURCE_USERNAME, SPRING_DATASOURCE_PASSWORD.
            Expected collation: --collation, else NEW_DATABASE_COLLATION, else SQL_Latin1_General_CP1_CI_AS.""";

    private final String url;
    private final String username;
    private final String password;
    private final PrintStream out;
    private final PrintStream err;
    private final Clock clock;
    private final String expectedCollation;

    /** Expects {@link #DEFAULT_COLLATION} unless {@code --collation} says otherwise. */
    public NewDatabaseCommand(String url, String username, String password, PrintStream out, PrintStream err, Clock clock) {
        this(url, username, password, out, err, clock, null);
    }

    /** {@code expectedCollation}: null or blank for {@link #DEFAULT_COLLATION}. */
    public NewDatabaseCommand(String url, String username, String password, PrintStream out, PrintStream err, Clock clock,
                              String expectedCollation) {
        this.url = url;
        this.username = username;
        this.password = password;
        this.out = out;
        this.err = err;
        this.clock = clock;
        this.expectedCollation = expectedCollation == null || expectedCollation.isBlank() ? DEFAULT_COLLATION
                : expectedCollation.trim();
    }

    public static void main(String[] args) {
        Map<String, String> env = System.getenv();
        var url = env.get("SPRING_DATASOURCE_URL");
        if (url == null || url.isBlank()) {
            System.err.println("SPRING_DATASOURCE_URL is not set (with SPRING_DATASOURCE_USERNAME and _PASSWORD).");
            System.exit(USAGE);
        }
        var command = new NewDatabaseCommand(url, env.get("SPRING_DATASOURCE_USERNAME"), env.get("SPRING_DATASOURCE_PASSWORD"),
                System.out, System.err, Clock.systemUTC(), env.get("NEW_DATABASE_COLLATION"));
        System.exit(command.run(args));
    }

    /** Runs the command; returns the exit code. */
    public int run(String[] args) {
        var starter = false;
        var collation = expectedCollation;
        for (int i = 0; i < args.length; i++) {
            var arg = args[i];
            if ("--starter".equals(arg)) {
                starter = true;
            } else if ("--collation".equals(arg) && i + 1 < args.length && !args[i + 1].isBlank()) {
                collation = args[++i].trim();
            } else {
                err.println("Unknown option: " + arg);
                err.println(USAGE_TEXT);
                return USAGE;
            }
        }
        var started = clock.instant();
        try {
            var built = CustomerDatabaseBuilder.build(url, username, password, collation, starter, false);
            out.println("Schema at version " + built.version() + ": " + built.migrationsApplied()
                    + " migration(s) applied (the baseline and any after it).");
            if (starter) {
                out.println("Starter template applied (meal periods, catalogue subcategories, component and count-sheet categories).");
            } else {
                out.println("No starter template (run again with --starter on a new database to include it).");
            }
            out.println("Done in " + Duration.between(started, clock.instant()).toMillis() + " ms. "
                    + "Next: create the first admin with FirstAdminCommand.");
            return OK;
        } catch (CustomerDatabaseBuilder.RefusedException e) {
            err.println("Refused: " + e.getMessage());
            return REFUSED;
        } catch (SQLException e) {
            err.println("Failed: database error (SQL state " + e.getSQLState() + "): " + e.getMessage());
            return FAILED;
        } catch (FlywayException e) {
            err.println("Failed: " + e.getMessage());
            return FAILED;
        } catch (IOException | RuntimeException e) {
            err.println("Failed: " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            return FAILED;
        }
    }

    /** The starter template on its own (the tests apply it twice). */
    static void applyStarter(Connection connection) throws IOException, SQLException {
        CustomerDatabaseBuilder.applyStarter(connection);
    }
}
