package com.optimumscs.pos.imports;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.optimumscs.pos.menu.MealPeriod;
import com.optimumscs.pos.menu.MealPeriodAdminService;
import com.optimumscs.pos.menu.MealPeriodRepository;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * T3-4: meal periods, through MealPeriodAdminService (the Meal periods screen). NAME, START and END (HH:mm; 7:00 reads
 * as 07:00), SORT ORDER (optional). A row matches a period by name, ignoring case; a new one is a timed period for set
 * meals, as on the screen. The All Day period matches by its name and takes no times.
 */
@Component
class MealPeriodImporter implements Importer {
    private static final Map<String, String> COLUMNS = ImportErrors.columns(
            "name", "NAME", "startTime", "START", "endTime", "END", "sortOrder", "SORT ORDER");

    private final MealPeriodAdminService service;
    private final MealPeriodRepository repository;
    private final ObjectMapper objectMapper;

    MealPeriodImporter(MealPeriodAdminService service, MealPeriodRepository repository, ObjectMapper objectMapper) {
        this.service = service;
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    @Override
    public String type() {
        return "meal-periods";
    }

    @Override
    public List<List<String>> template() {
        return List.of(List.of("NAME", "START", "END", "SORT ORDER"),
                List.of("Breakfast", "06:30", "10:30", "10"),
                List.of("Lunch", "11:30", "14:30", "20"));
    }

    @Override
    public void run(CsvFile file, ImportResult result, boolean apply) {
        var name = file.column("NAME", "MEAL PERIOD", "PERIOD");
        var start = file.column("START", "START TIME", "FROM");
        var end = file.column("END", "END TIME", "TO");
        var sortOrder = file.column("SORT ORDER", "SORT");
        if (name == null) {
            result.error(null, "The file needs a NAME column.");
            return;
        }
        for (var row : file.rows()) {
            result.attempt(row.number(), COLUMNS, () -> {
                var rowName = ImportCells.required(row.cell(name), "NAME");
                result.claim(row.number(), rowName, earlier -> "'" + rowName + "' is also in row " + earlier);
                var rowSort = ImportCells.optionalWholeNumber(row.cell(sortOrder), "SORT ORDER");
                var body = objectMapper.createObjectNode();
                body.put("name", rowName);
                time(body, "startTime", row.cell(start));
                time(body, "endTime", row.cell(end));
                if (rowSort != null) {
                    body.put("sortOrder", rowSort);
                }

                var existing = repository.findByName(rowName);
                if (existing.isEmpty()) {
                    service.create(body);
                    result.created();
                } else if (same(existing.get(), body, rowSort)) {
                    result.unchanged();
                } else {
                    service.update(existing.get().getId(), body);
                    result.updated();
                }
            });
        }
    }

    /** "7:00" is sent as "07:00"; anything else as written, for the service's own check (HH:mm). Blank is no time. */
    private static void time(ObjectNode body, String field, String cell) {
        if (cell.isBlank()) {
            return;
        }
        var text = cell.strip();
        body.put(field, text.matches("\\d:\\d{2}(:\\d{2})?") ? "0" + text : text);
    }

    private static boolean same(MealPeriod period, ObjectNode body, Integer sortOrder) {
        return period.getName().equals(body.get("name").asText())
                && Objects.equals(period.getStartTime(), parsed(body, "startTime"))
                && Objects.equals(period.getEndTime(), parsed(body, "endTime"))
                && (sortOrder == null || sortOrder == period.getSortOrder());
    }

    private static LocalTime parsed(ObjectNode body, String field) {
        var node = body.get(field);
        if (node == null) {
            return null;
        }
        try {
            return LocalTime.parse(node.asText());
        } catch (RuntimeException e) {
            return LocalTime.MIDNIGHT.minusNanos(1);
        }
    }
}
