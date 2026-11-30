package com.optimumscs.pos.ops;

import com.optimumscs.pos.auth.invite.InviteLinks;
import com.optimumscs.pos.provisioning.FirstAdmins;

import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * T0-6a: the operator's first-admin command (runbook: docs/2026-11-21-first-admin-and-invites.md).
 *
 * <p>Creates the customer's first administrator with no password or PIN, and a FIRST_ADMIN invite
 * link valid for 72 hours, in one transaction. The link is printed to this terminal (stdout) once
 * and nowhere else: this class has no logger, never starts Spring, and the web app never calls it.
 * It is one of the files allowed to print to the console (NoConsolePrintingTest). T3-2: the work itself is
 * {@link FirstAdmins}, which the provisioning worker and the portal call too.
 *
 * <pre>
 * java -cp app.jar -Dloader.main=com.optimumscs.pos.ops.FirstAdminCommand \
 *      org.springframework.boot.loader.launch.PropertiesLauncher \
 *      --name "Full Name" --email person@example.com [--base-url https://pos.example.com]
 *      [--force --reason "why"]
 * </pre>
 *
 * <p>Database: SPRING_DATASOURCE_URL, SPRING_DATASOURCE_USERNAME, SPRING_DATASOURCE_PASSWORD from the
 * environment (never printed). Base URL: --base-url (the customer's own address), else no link (the
 * token is printed with how to build the link).
 *
 * <p>Refuses when an active, non-demo ADMIN who has set a password exists, unless --force with a
 * --reason, which is stored on the invite (operator_forced, operator_reason). Running it again for
 * the same email while that admin hasn't finished setting up replaces their link.
 *
 * <p>Exit codes: 0 done, 2 usage, 3 refused, 4 failed.
 */
public final class FirstAdminCommand {
    public static final int OK = 0;
    public static final int USAGE = 2;
    public static final int REFUSED = 3;
    public static final int FAILED = 4;

    /** The first-admin link always lasts 72 hours (the site setting may not be set up yet). */
    public static final int EXPIRY_HOURS = FirstAdmins.EXPIRY_HOURS;

    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final String USAGE_TEXT = """
            Usage: --name "Full Name" --email person@example.com [--base-url https://pos.example.com]
                   [--force --reason "why another first admin is needed"]
            Database from SPRING_DATASOURCE_URL, SPRING_DATASOURCE_USERNAME, SPRING_DATASOURCE_PASSWORD.""";

    /** Opens the database connection; replaced in tests. */
    @FunctionalInterface
    public interface ConnectionSource {
        Connection open() throws SQLException;
    }

    private final ConnectionSource connections;
    private final PrintStream out;
    private final PrintStream err;
    private final Clock clock;

    public FirstAdminCommand(ConnectionSource connections, PrintStream out,
                             PrintStream err, Clock clock) {
        this.connections = connections;
        this.out = out;
        this.err = err;
        this.clock = clock;
    }

    public static void main(String[] args) {
        var env = System.getenv();
        if (env.get("SPRING_DATASOURCE_URL") == null || env.get("SPRING_DATASOURCE_URL").isBlank()) {
            System.err.println("SPRING_DATASOURCE_URL is not set (with SPRING_DATASOURCE_USERNAME and _PASSWORD).");
            System.exit(USAGE);
        }
        ConnectionSource source = () -> DriverManager.getConnection(env.get("SPRING_DATASOURCE_URL"),
                env.get("SPRING_DATASOURCE_USERNAME"), env.get("SPRING_DATASOURCE_PASSWORD"));
        var code = new FirstAdminCommand(source, System.out, System.err, Clock.systemUTC()).run(args);
        System.exit(code);
    }

    /** Runs the command; returns the exit code. */
    public int run(String[] args) {
        Map<String, String> options;
        try {
            options = parse(args);
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println(USAGE_TEXT);
            return USAGE;
        }
        var name = options.get("name") == null ? "" : options.get("name").trim();
        var email = options.get("email") == null ? "" : options.get("email").trim().toLowerCase(Locale.ROOT);
        var force = options.containsKey("force");
        var reason = options.get("reason") == null ? null : options.get("reason").trim();
        if (name.isEmpty() || name.length() > 255) {
            return usage("--name is required (at most 255 characters).");
        }
        if (!EMAIL.matcher(email).matches() || email.length() > 255) {
            return usage("--email must be a valid email address.");
        }
        if (force && (reason == null || reason.isEmpty() || reason.length() > 500)) {
            return usage("--force needs --reason \"...\" (at most 500 characters), stored on the invite.");
        }
        if (!force && reason != null) {
            return usage("--reason is only used with --force.");
        }
        String baseUrl;
        try {
            var given = options.get("base-url");
            baseUrl = InviteLinks.normalizeBase(given, "--base-url");
        } catch (IllegalStateException e) {
            return usage(e.getMessage());
        }

        try (var connection = connections.open()) {
            return create(connection, name, email, force, reason, baseUrl);
        } catch (SQLException e) {
            // The driver's message can name the server but never the password; the SQL state helps the operator.
            err.println("Failed: database error (SQL state " + e.getSQLState() + "): " + e.getMessage());
            return FAILED;
        } catch (RuntimeException e) {
            err.println("Failed: " + e.getClass().getSimpleName());
            return FAILED;
        }
    }

    private int create(Connection connection, String name, String email, boolean force, String reason, String baseUrl)
            throws SQLException {
        FirstAdmins.Issued issued;
        try {
            issued = FirstAdmins.create(connection, clock, name, email, force, reason, true);
        } catch (FirstAdmins.RefusedException e) {
            err.println("Refused: " + e.getMessage());
            return REFUSED;
        }
        out.println("First admin ready: user " + issued.userId() + ", invite " + issued.inviteId() + ", expires "
                + issued.expiresAt() + " UTC" + (force ? " (forced)" : "") + ".");
        var link = InviteLinks.link(baseUrl, issued.token());
        if (link != null) {
            out.println("Send this link to " + email + " over a private channel. It works once:");
            out.println(link);
        } else {
            out.println("No --base-url given: the link is <frontend address>/invite#t=<token>. Token (works once):");
            out.println(issued.token());
        }
        out.println("This is the only time the link is shown. Lost it? Run this again for the same email.");
        return OK;
    }

    private int usage(String message) {
        err.println(message);
        err.println(USAGE_TEXT);
        return USAGE;
    }

    private static Map<String, String> parse(String[] args) {
        var options = new HashMap<String, String>();
        for (int i = 0; i < args.length; i++) {
            var arg = args[i];
            switch (arg) {
                case "--force" -> options.put("force", "true");
                case "--name", "--email", "--reason", "--base-url" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException(arg + " needs a value.");
                    }
                    options.put(arg.substring(2), args[++i]);
                }
                default -> throw new IllegalArgumentException("Unknown option: " + arg);
            }
        }
        return options;
    }
}
