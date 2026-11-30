package com.optimumscs.pos.provisioning;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

/**
 * T3-2: the provisioning worker's queue (platform table provisioning_requests, V6). The portal enqueues; a worker claims
 * one request at a time, renews its lease before each stage, and finishes it. Ownership is the worker id on the row: a
 * worker whose lease ran out and was claimed by another can no longer renew or finish, so it stops without recording
 * anything. Times come from the clock given, so the tests can move it.
 */
public final class ProvisioningQueue {
    public enum Kind { PROVISION, MIGRATE }

    /** A claimed request. The first admin's name and email: PROVISION only, until it succeeds. */
    public record Request(long id, long tenantId, String slug, Kind kind, int attempts, String firstAdminName,
                          String firstAdminEmail) {
    }

    private final JdbcTemplate platform;
    private final Clock clock;

    public ProvisioningQueue(JdbcTemplate platform, Clock clock) {
        this.platform = platform;
        this.clock = clock;
    }

    /** Queues a request; the database refuses a second open one for the customer (UX_provisioning_requests_one_open). */
    public long enqueue(long tenantId, Kind kind, String requestedBy, String firstAdminName, String firstAdminEmail) {
        return platform.queryForObject("INSERT INTO provisioning_requests (tenant_id, kind, state, requested_by, requested_at, "
                        + "first_admin_name, first_admin_email) OUTPUT INSERTED.id VALUES (?, ?, 'QUEUED', ?, ?, ?, ?)", Long.class,
                tenantId, kind.name(), cut(requestedBy, 100), now(), firstAdminName, firstAdminEmail);
    }

    /**
     * Claims the oldest QUEUED request, or a RUNNING one whose lease has run out (its worker stopped), in one statement:
     * READPAST skips a row another worker is claiming at that moment, so two workers never get the same request. The
     * stage rows a stopped worker left RUNNING are closed as FAILED.
     */
    public Optional<Request> claim(String worker, Duration lease) {
        var now = clock.instant();
        var claimed = platform.query("""
                WITH next AS (
                    SELECT TOP (1) * FROM provisioning_requests WITH (UPDLOCK, READPAST, ROWLOCK)
                    WHERE state = 'QUEUED' OR (state = 'RUNNING' AND lease_until < ?)
                    ORDER BY requested_at, id)
                UPDATE next SET state = 'RUNNING', worker = ?, lease_until = ?, attempts = attempts + 1
                OUTPUT INSERTED.id, INSERTED.tenant_id, INSERTED.kind, INSERTED.attempts, INSERTED.first_admin_name,
                       INSERTED.first_admin_email""",
                (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)},
                Timestamp.from(now), cut(worker, 100), Timestamp.from(now.plus(lease)));
        if (claimed.isEmpty()) {
            return Optional.empty();
        }
        var id = claimed.get(0)[0];
        platform.update("UPDATE provisioning_runs SET outcome = 'FAILED', finished_at = ?, message = 'the worker stopped during this stage' "
                + "WHERE request_id = ? AND outcome = 'RUNNING'", Timestamp.from(now), id);
        return Optional.of(platform.queryForObject("SELECT r.id, r.tenant_id, t.slug, r.kind, r.attempts, r.first_admin_name, "
                + "r.first_admin_email FROM provisioning_requests r JOIN tenants t ON t.id = r.tenant_id WHERE r.id = ?",
                (rs, i) -> new Request(rs.getLong(1), rs.getLong(2), rs.getString(3), Kind.valueOf(rs.getString(4)), rs.getInt(5),
                        rs.getString(6), rs.getString(7)), id));
    }

    /** Extends the lease and records the stage; false when this worker no longer owns the request. */
    public boolean renew(long id, String worker, Duration lease, String stage) {
        var now = clock.instant();
        return platform.update("UPDATE provisioning_requests SET lease_until = ?, stage = ? WHERE id = ? AND worker = ? AND state = 'RUNNING'",
                Timestamp.from(now.plus(lease)), stage, id, cut(worker, 100)) > 0;
    }

    /**
     * SUCCEEDED (the first admin's name and email cleared) or FAILED, with a message that is never a secret; false when
     * this worker no longer owns the request (nothing written).
     */
    public boolean finish(long id, String worker, boolean succeeded, String message) {
        return platform.update("UPDATE provisioning_requests SET state = ?, finished_at = ?, message = ?, "
                        + "first_admin_name = CASE WHEN ? = 1 THEN NULL ELSE first_admin_name END, "
                        + "first_admin_email = CASE WHEN ? = 1 THEN NULL ELSE first_admin_email END "
                        + "WHERE id = ? AND worker = ? AND state = 'RUNNING'",
                succeeded ? "SUCCEEDED" : "FAILED", now(), cut(message, 1000), succeeded, succeeded, id, cut(worker, 100)) > 0;
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }

    private static String cut(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max);
    }
}
