package com.optimumscs.pos.imports;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * T3-4: the customer's own record of every apply (import_runs, V117, insert-only): who, which file type, the
 * counts, and whether it was saved. Counts only; no row of the file is kept.
 */
@Component
class ImportRuns {
    private final JdbcTemplate jdbc;

    ImportRuns(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void record(ImportResult result, boolean applied, long userId, String userName, LocalDateTime atUtc) {
        jdbc.update("""
                        INSERT INTO [import_runs] ([data_type], [outcome], [file_rows], [created_count], [updated_count],
                            [unchanged_count], [skipped_count], [error_count], [applied_by], [applied_by_name], [applied_at])
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                result.type(), applied ? "APPLIED" : "REFUSED", result.rows(), result.createdCount(),
                result.updatedCount(), result.unchangedCount(), result.skippedCount(), result.errors().size(),
                userId, userName, atUtc);
    }
}
