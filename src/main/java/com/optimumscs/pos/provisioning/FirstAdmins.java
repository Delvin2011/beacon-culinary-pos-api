package com.optimumscs.pos.provisioning;

import com.optimumscs.pos.auth.invite.InviteTokens;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * T0-6a's first administrator (docs/2026-11-21-first-admin-and-invites.md): a customer's first ADMIN with no password or
 * PIN and, unless asked not to, a FIRST_ADMIN invite valid for {@value #EXPIRY_HOURS} hours, in one transaction under the
 * {@code pos-first-admin} application lock. T3-2 moved it here from the first-admin command, which calls it, so the
 * provisioning worker and the portal share it.
 *
 * <p>Refuses when an active, non-demo ADMIN who has set a password exists, unless {@code force} with a reason (stored on
 * the invite). An unfinished first admin with the same email is reused: with an invite, their earlier link is revoked
 * (REPLACED). Only the token's hash is stored; the token is returned to the caller once and never logged here.
 */
public final class FirstAdmins {
    /** The first-admin link always lasts 72 hours (the site setting may not be set up yet). */
    public static final int EXPIRY_HOURS = 72;

    /** The admin's user id, and with an invite its id, expiry (UTC) and token (null without one). */
    public record Issued(long userId, Long inviteId, LocalDateTime expiresAt, String token) {
    }

    /** Not done: the reason, for the operator. Holds no token or credential. */
    public static final class RefusedException extends Exception {
        public RefusedException(String message) {
            super(message);
        }
    }

    private FirstAdmins() {
    }

    /**
     * Creates (or reuses) the first admin. {@code withInvite} false (T3-2's provisioning worker): the admin only, and an
     * unfinished first admin's existing link is left alone; the operator issues the link from the portal.
     */
    public static Issued create(Connection connection, Clock clock, String name, String email, boolean force, String reason,
                                boolean withInvite) throws SQLException, RefusedException {
        if (!schemaReady(connection)) {
            throw new RefusedException("the database is not migrated to V116 yet. Start the app once (it applies the "
                    + "migrations), then run this again.");
        }
        // One first-admin run at a time. A session lock: with auto-commit off, SQL Server opens the
        // transaction only at the first data statement, so a transaction-owned lock can't be taken first.
        if (!lock(connection)) {
            throw new RefusedException("another first-admin run is in progress. Try again shortly.");
        }
        try {
            connection.setAutoCommit(false);
            try {
                var issued = createInTransaction(connection, clock, name, email, force, reason, withInvite);
                connection.commit();
                return issued;
            } catch (SQLException | RuntimeException | RefusedException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        } finally {
            unlock(connection);
        }
    }

    private static boolean lock(Connection connection) throws SQLException {
        try (var call = connection.prepareStatement(
                "DECLARE @r INT; EXEC @r = sp_getapplock @Resource = 'pos-first-admin', @LockMode = 'Exclusive', "
                        + "@LockOwner = 'Session', @LockTimeout = 10000; SELECT @r AS [result]");
             var rs = call.executeQuery()) {
            return rs.next() && rs.getInt(1) >= 0;
        }
    }

    private static void unlock(Connection connection) throws SQLException {
        try (var call = connection.prepareStatement(
                "EXEC sp_releaseapplock @Resource = 'pos-first-admin', @LockOwner = 'Session'")) {
            call.execute();
        }
    }

    private static Issued createInTransaction(Connection connection, Clock clock, String name, String email, boolean force,
                                              String reason, boolean withInvite) throws SQLException, RefusedException {
        long realAdmins;
        try (var count = connection.prepareStatement("""
                SELECT COUNT(*) FROM [users] WITH (UPDLOCK, HOLDLOCK)
                WHERE [role] = 'ADMIN' AND [active] = 1 AND [is_demo] = 0 AND [password] IS NOT NULL""");
             var rs = count.executeQuery()) {
            rs.next();
            realAdmins = rs.getLong(1);
        }
        if (realAdmins > 0 && !force) {
            throw new RefusedException(realAdmins + " active admin(s) already set up. Use the staff screen to add "
                    + "admins, or --force --reason \"...\" if none of them can sign in (see the runbook).");
        }

        Long userId = null;
        try (var find = connection.prepareStatement(
                "SELECT [id], [role], [active], [is_demo], [password] FROM [users] WITH (UPDLOCK, HOLDLOCK) WHERE LOWER([email]) = ?")) {
            find.setString(1, email);
            try (var rs = find.executeQuery()) {
                if (rs.next()) {
                    var reusable = "ADMIN".equals(rs.getString("role")) && rs.getBoolean("active")
                            && !rs.getBoolean("is_demo") && rs.getString("password") == null;
                    if (!reusable) {
                        throw new RefusedException("that email belongs to an existing account that isn't an unfinished "
                                + "first admin. Use another email, or manage that account in the staff screen.");
                    }
                    userId = rs.getLong("id");
                }
            }
        }

        var now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
        if (userId == null) {
            try (var insert = connection.prepareStatement("""
                    INSERT INTO [users] ([name], [email], [password], [role], [pin_hash], [active])
                    OUTPUT INSERTED.[id] VALUES (?, ?, NULL, 'ADMIN', NULL, 1)""")) {
                insert.setNString(1, name);
                insert.setNString(2, email);
                try (var rs = insert.executeQuery()) {
                    rs.next();
                    userId = rs.getLong(1);
                }
            }
        } else if (withInvite) {
            try (var revoke = connection.prepareStatement("""
                    UPDATE [user_invites] SET [revoked_at] = ?, [revoke_reason] = 'REPLACED'
                    WHERE [user_id] = ? AND [used_at] IS NULL AND [revoked_at] IS NULL""")) {
                revoke.setTimestamp(1, Timestamp.valueOf(now));
                revoke.setLong(2, userId);
                revoke.executeUpdate();
            }
        }
        if (!withInvite) {
            return new Issued(userId, null, null, null);
        }

        var token = InviteTokens.newToken();
        var expiresAt = now.plusHours(EXPIRY_HOURS);
        long inviteId;
        try (var insert = connection.prepareStatement("""
                INSERT INTO [user_invites] ([user_id], [purpose], [credentials], [token_hash], [created_via],
                                            [operator_forced], [operator_reason], [created_at], [expires_at])
                OUTPUT INSERTED.[id]
                VALUES (?, 'FIRST_ADMIN', 'BOTH', ?, 'OPERATOR', ?, ?, ?, ?)""")) {
            insert.setLong(1, userId);
            insert.setString(2, InviteTokens.hash(token));
            insert.setBoolean(3, force);
            insert.setNString(4, force ? reason : null);
            insert.setTimestamp(5, Timestamp.valueOf(now));
            insert.setTimestamp(6, Timestamp.valueOf(expiresAt));
            try (var rs = insert.executeQuery()) {
                rs.next();
                inviteId = rs.getLong(1);
            }
        }
        return new Issued(userId, inviteId, expiresAt, token);
    }

    private static boolean schemaReady(Connection connection) throws SQLException {
        try (var check = connection.prepareStatement(
                "SELECT CASE WHEN OBJECT_ID('user_invites') IS NOT NULL AND COL_LENGTH('users', 'is_demo') IS NOT NULL THEN 1 ELSE 0 END");
             var rs = check.executeQuery()) {
            return rs.next() && rs.getInt(1) == 1;
        }
    }
}
