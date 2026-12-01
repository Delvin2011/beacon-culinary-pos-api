package com.optimumscs.pos.imports;

import com.optimumscs.pos.auth.invite.InviteRuleException;
import com.optimumscs.pos.devices.DeviceException;
import com.optimumscs.pos.inventory.InvalidInventoryRequestException;
import com.optimumscs.pos.inventory.LocationRuleException;
import com.optimumscs.pos.menu.InvalidMenuRequestException;
import com.optimumscs.pos.menu.MealPeriodRuleException;
import com.optimumscs.pos.menu.MealPeriodValidationException;
import com.optimumscs.pos.menu.MenuRuleException;
import com.optimumscs.pos.staff.StaffExceptions;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * T3-4: the screens' own rule messages, as a row's error. A rule exception's field errors are listed with the file's
 * column names (sortOrder becomes SORT ORDER). Returns null for anything that isn't a rule: the run stops.
 */
final class ImportErrors {
    private ImportErrors() {
    }

    static String describe(RuntimeException e, Map<String, String> columns) {
        if (e instanceof LocationRuleException rule) {
            return withFields(rule.getMessage(), rule.getDetails(), columns);
        }
        if (e instanceof InviteRuleException rule) {
            return withFields(rule.getMessage(), rule.getDetails(), columns);
        }
        if (e instanceof MealPeriodValidationException invalid) {
            return fields(invalid.getErrors(), columns);
        }
        if (e instanceof StaffExceptions.Invalid invalid) {
            return fields(invalid.getErrors(), columns);
        }
        if (e instanceof MenuRuleException || e instanceof InvalidMenuRequestException
                || e instanceof MealPeriodRuleException || e instanceof InvalidInventoryRequestException
                || e instanceof StaffExceptions.Conflict || e instanceof DeviceException) {
            return e.getMessage();
        }
        return null;
    }

    /**
     * A request field's column in the file, given as pairs (field, column) in the file's column order: a row's field
     * errors are listed in that order, whatever order the service keeps them in.
     */
    static Map<String, String> columns(String... fieldsAndColumns) {
        var columns = new LinkedHashMap<String, String>();
        for (var i = 0; i + 1 < fieldsAndColumns.length; i += 2) {
            columns.put(fieldsAndColumns[i], fieldsAndColumns[i + 1]);
        }
        return Collections.unmodifiableMap(columns);
    }

    /** The request's Bean Validation rules, the ones its controller checks with @Valid: a row problem listing every one. */
    static void validate(Validator validator, Object request, Map<String, String> columns) {
        var violations = validator.validate(request);
        if (!violations.isEmpty()) {
            var order = order(columns);
            throw new ImportResult.RowProblem(violations.stream()
                    .sorted(Comparator.comparing((ConstraintViolation<Object> v) -> v.getPropertyPath().toString(), order)
                            .thenComparing(ConstraintViolation::getMessage))
                    .map(v -> column(v.getPropertyPath().toString(), columns) + ": " + v.getMessage())
                    .collect(Collectors.joining("; ")));
        }
    }

    private static String withFields(String message, Map<String, Object> details, Map<String, String> columns) {
        if (details != null && details.get("fields") instanceof Map<?, ?> fields && !fields.isEmpty()) {
            return fields(fields, columns);
        }
        return message;
    }

    private static String fields(Map<?, ?> fields, Map<String, String> columns) {
        return fields.entrySet().stream()
                .sorted(Comparator.comparing(entry -> String.valueOf(entry.getKey()), order(columns)))
                .map(entry -> column(String.valueOf(entry.getKey()), columns) + ": " + entry.getValue())
                .collect(Collectors.joining("; "));
    }

    /** Fields in the file's column order; fields with no column after them, by name. */
    private static Comparator<String> order(Map<String, String> columns) {
        var positions = List.copyOf(columns.keySet());
        return Comparator.comparingInt((String field) -> positions.contains(field) ? positions.indexOf(field) : positions.size())
                .thenComparing(Comparator.naturalOrder());
    }

    private static String column(String field, Map<String, String> columns) {
        return columns.getOrDefault(field, field);
    }
}
