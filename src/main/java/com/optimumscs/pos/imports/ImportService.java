package com.optimumscs.pos.imports;

import com.optimumscs.pos.auth.AuthService;
import com.optimumscs.pos.common.UtcTimestamps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * T3-4: a customer's CSV import, run in the customer's own database. Validate and apply run the same rows through
 * the same services in one transaction: a validation always rolls back; an apply commits only when no row has an
 * error, so it saves everything or nothing. Every apply, saved or refused, is recorded in import_runs. The log gets
 * counts, row numbers and the admin's id; never a row's contents.
 */
@Service
public class ImportService {
    private static final Logger log = LoggerFactory.getLogger(ImportService.class);

    private final Map<String, Importer> importers;
    private final TransactionTemplate transactions;
    private final ImportRuns runs;
    private final AuthService authService;
    private final Clock clock;

    ImportService(List<Importer> importers, TransactionTemplate transactions, ImportRuns runs, AuthService authService,
                  Clock clock) {
        this.importers = importers.stream().collect(Collectors.toMap(Importer::type, i -> i, (a, b) -> a, LinkedHashMap::new));
        this.transactions = transactions;
        this.runs = runs;
        this.authService = authService;
        this.clock = clock;
    }

    /** What a validate or apply returns. {@code applied} is true only when an apply saved the file. */
    public record Response(String type, boolean applied, int rows, Summary summary, List<ImportResult.RowError> errors,
                           List<String> notes, List<ImportResult.IssuedLink> invites) {
    }

    public record Summary(int create, int update, int unchanged, int skipped) {
    }

    public boolean knows(String type) {
        return importers.containsKey(type);
    }

    /** The template as CSV text: header and two example rows, comma separated. */
    public Optional<String> template(String type) {
        return Optional.ofNullable(importers.get(type)).map(importer -> importer.template().stream()
                .map(row -> row.stream().map(ImportService::quoted).collect(Collectors.joining(",")))
                .collect(Collectors.joining("\r\n", "", "\r\n")));
    }

    public Response run(String type, byte[] bytes, boolean apply) {
        var importer = importers.get(type);
        CsvFile file;
        try {
            file = CsvFile.read(bytes);
        } catch (CsvFile.Refused refused) {
            var result = new ImportResult(type, 0);
            result.error(null, refused.getMessage());
            return finish(result, apply, false);
        }

        var result = new ImportResult(type, file.rows().size());
        try {
            transactions.executeWithoutResult(status -> {
                importer.run(file, result, apply);
                if (!apply || result.hasErrors()) {
                    status.setRollbackOnly();
                }
            });
        } catch (ImportResult.Stop stop) {
            // The database's own message may quote the row's values, so only the exception's type is logged.
            log.warn("Import stopped; type={} row={} cause={}", type, stop.row(), stop.getCause().getClass().getName());
            result.error(stop.row(), "This row couldn't be saved, so nothing in the file was saved. Check the row and try again.");
        }
        return finish(result, apply, apply && !result.hasErrors());
    }

    private Response finish(ImportResult result, boolean apply, boolean applied) {
        if (apply) {
            var user = authService.getCurrentUser();
            runs.record(result, applied, user.getId(), user.getName(), UtcTimestamps.nowUtc(clock));
            log.info("Import {}; type={} rows={} created={} updated={} unchanged={} skipped={} errors={} by={}",
                    applied ? "applied" : "refused", result.type(), result.rows(), result.createdCount(),
                    result.updatedCount(), result.unchangedCount(), result.skippedCount(), result.errors().size(),
                    user.getId());
        }
        return new Response(result.type(), applied, result.rows(),
                new Summary(result.createdCount(), result.updatedCount(), result.unchangedCount(), result.skippedCount()),
                result.errors(), result.notes(), applied ? result.links() : List.of());
    }

    private static String quoted(String cell) {
        return cell.contains(",") || cell.contains("\"") || cell.contains("\n")
                ? "\"" + cell.replace("\"", "\"\"") + "\"" : cell;
    }
}
