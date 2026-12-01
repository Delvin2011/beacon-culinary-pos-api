package com.optimumscs.pos.imports;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * T3-4: what one validate or apply found: counts, every row's error, notes about columns or rows the system doesn't
 * model, and (apply only) the set-up links of staff invited. Importers fill it row by row through {@link #attempt}.
 */
public final class ImportResult {
    /** A problem with a row, or with the whole file when {@code row} is null. */
    public record RowError(Integer row, String message) {
    }

    /**
     * A new staff member's set-up link and its token, as POST /admin/staff returns them (the link is null when the
     * customer has no address, e.g. a single-customer install): returned once, in the apply response, never stored
     * or logged.
     */
    public record IssuedLink(int row, long staffId, String name, String token, String link, Instant expiresAt) {
        @Override
        public String toString() {
            return "IssuedLink[row=" + row + ", staffId=" + staffId + ", token=<hidden>, expiresAt=" + expiresAt + "]";
        }
    }

    /** A row's own problem, found by an importer before or instead of calling a service. */
    public static final class RowProblem extends RuntimeException {
        public RowProblem(String message) {
            super(message, null, false, false);
        }
    }

    /** A row failed in a way no rule describes (the database refused it): the run stops and nothing is saved. */
    static final class Stop extends RuntimeException {
        private final int row;

        Stop(int row, RuntimeException cause) {
            super(null, cause, false, false);
            this.row = row;
        }

        int row() {
            return row;
        }
    }

    private final String type;
    private final int rows;
    private int created;
    private int updated;
    private int unchanged;
    private int skipped;
    private final List<RowError> errors = new ArrayList<>();
    private final LinkedHashSet<String> notes = new LinkedHashSet<>();
    private final List<IssuedLink> links = new ArrayList<>();
    private final Map<String, Integer> keys = new HashMap<>();

    public ImportResult(String type, int rows) {
        this.type = type;
        this.rows = rows;
    }

    /**
     * Runs one row's work. A {@link RowProblem} or a service's rule exception becomes that row's error (its fields
     * named by {@code columns}, e.g. sortOrder as SORT ORDER); anything else stops the run.
     */
    public void attempt(int row, Map<String, String> columns, Runnable work) {
        try {
            work.run();
        } catch (RowProblem problem) {
            error(row, problem.getMessage());
        } catch (RuntimeException e) {
            var message = ImportErrors.describe(e, columns);
            if (message == null) {
                throw new Stop(row, e);
            }
            error(row, message);
        }
    }

    /**
     * Claims a row's natural key (compared ignoring case); a problem when an earlier row of the file has it, so a
     * file can't create a record and then change it in the same run.
     */
    public void claim(int row, String key, Function<Integer, String> duplicateMessage) {
        var earlier = keys.putIfAbsent(key.toLowerCase(Locale.ROOT), row);
        if (earlier != null) {
            throw new RowProblem(duplicateMessage.apply(earlier));
        }
    }

    public void error(Integer row, String message) {
        errors.add(new RowError(row, message));
    }

    public void note(String note) {
        notes.add(note);
    }

    public void created() {
        created++;
    }

    public void updated() {
        updated++;
    }

    public void unchanged() {
        unchanged++;
    }

    public void skipped() {
        skipped++;
    }

    public void link(IssuedLink link) {
        links.add(link);
    }

    public boolean hasErrors() {
        return !errors.isEmpty();
    }

    public String type() {
        return type;
    }

    public int rows() {
        return rows;
    }

    public int createdCount() {
        return created;
    }

    public int updatedCount() {
        return updated;
    }

    public int unchangedCount() {
        return unchanged;
    }

    public int skippedCount() {
        return skipped;
    }

    public List<RowError> errors() {
        return List.copyOf(errors);
    }

    public List<String> notes() {
        return List.copyOf(notes);
    }

    public List<IssuedLink> links() {
        return List.copyOf(links);
    }
}
