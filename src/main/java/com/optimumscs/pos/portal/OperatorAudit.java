package com.optimumscs.pos.portal;

import com.optimumscs.pos.common.logging.RequestLogContext;
import com.optimumscs.pos.tenancy.PlatformDatabase;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * T3-1: the operators' audit log, operator_audit in the platform database (db/platform V4,
 * docs/2026-11-30-operator-sign-in.md): who (Entra's object id, name and email, as the ID token had them), what, on
 * what, the result, a fixed reason code and the request id. Never a secret, a token, an authorisation code or a cookie:
 * callers pass identity claims and codes only. T3-2 records every portal write here too, with the operator's own reason
 * for a suspend or an archive in detail (V6).
 */
@Component
public class OperatorAudit {
    public static final String SIGN_IN = "SIGN_IN";
    public static final String SIGN_IN_REFUSED = "SIGN_IN_REFUSED";
    public static final String SIGN_IN_FAILED = "SIGN_IN_FAILED";
    public static final String SIGN_OUT = "SIGN_OUT";
    public static final int MAX_PAGE_SIZE = 100;

    public enum Result { SUCCEEDED, REFUSED, FAILED }

    /** Who did it; all null when a sign-in failed before Entra proved an identity. */
    public record Operator(String objectId, String name, String email) {
        public static final Operator UNKNOWN = new Operator(null, null, null);
    }

    public record Entry(long id, Instant occurredAt, String operatorObjectId, String operatorName,
                        String operatorEmail, String action, String target, Result result, String reason,
                        String requestId, String detail) {
    }

    public record Page(List<Entry> items, int page, int size, boolean hasMore) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public OperatorAudit(PlatformDatabase platform, Clock clock) {
        this.jdbc = platform.jdbc();
        this.clock = clock;
    }

    /** One row: now (UTC), the request id from the log context; long values cut to their column. */
    public void record(Operator operator, String action, String target, Result result, String reason) {
        record(operator, action, target, result, reason, null);
    }

    /** T3-2: with the operator's own words (a suspend's or an archive's reason), at most 500 characters; never a secret. */
    public void record(Operator operator, String action, String target, Result result, String reason, String detail) {
        jdbc.update("INSERT INTO operator_audit (occurred_at, operator_object_id, operator_name, operator_email, action,"
                        + " target, result, reason, request_id, detail) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                Timestamp.valueOf(LocalDateTime.now(clock.withZone(ZoneOffset.UTC))),
                fit(operator.objectId(), 36), fit(operator.name(), 256), fit(operator.email(), 320),
                fit(action, 40), fit(target, 128), result.name(), fit(reason, 64),
                fit(MDC.get(RequestLogContext.REQUEST_ID), 64), fit(detail, 500));
    }

    /** Newest first; page from 0, size 1 to {@link #MAX_PAGE_SIZE}; hasMore by reading one extra row. */
    public Page page(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("page must be 0 or more and size 1 to " + MAX_PAGE_SIZE);
        }
        var rows = jdbc.query("SELECT id, occurred_at, operator_object_id, operator_name, operator_email, action, target,"
                        + " result, reason, request_id, detail FROM operator_audit ORDER BY occurred_at DESC, id DESC"
                        + " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",
                (rs, n) -> new Entry(rs.getLong("id"),
                        rs.getTimestamp("occurred_at").toLocalDateTime().toInstant(ZoneOffset.UTC),
                        rs.getString("operator_object_id"), rs.getString("operator_name"),
                        rs.getString("operator_email"), rs.getString("action"), rs.getString("target"),
                        Result.valueOf(rs.getString("result")), rs.getString("reason"), rs.getString("request_id"), rs.getString("detail")),
                (long) page * size, size + 1);
        var hasMore = rows.size() > size;
        return new Page(hasMore ? List.copyOf(rows.subList(0, size)) : rows, page, size, hasMore);
    }

    private static String fit(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
