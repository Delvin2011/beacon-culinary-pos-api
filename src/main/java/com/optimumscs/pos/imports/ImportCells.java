package com.optimumscs.pos.imports;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/** T3-4: reading one cell, with the problem named by its column ("PRICE is missing"). */
final class ImportCells {
    private ImportCells() {
    }

    static String required(String cell, String column) {
        if (cell.isBlank()) {
            throw new ImportResult.RowProblem(column + " is missing");
        }
        return cell.strip();
    }

    static BigDecimal number(String cell, String column) {
        var parsed = CsvNumbers.parse(cell);
        if (!parsed.ok()) {
            throw new ImportResult.RowProblem(column + " " + parsed.problem());
        }
        return parsed.value();
    }

    /** A whole number, or null when the cell is blank. */
    static Integer optionalWholeNumber(String cell, String column) {
        if (cell.isBlank()) {
            return null;
        }
        var value = number(cell, column);
        try {
            return value.stripTrailingZeros().intValueExact();
        } catch (ArithmeticException e) {
            throw new ImportResult.RowProblem(column + " '" + cell.strip() + "' must be a whole number");
        }
    }

    /** An enum constant by name; spaces and hyphens read as underscores ("light meals" is LIGHT_MEALS). */
    static <E extends Enum<E>> E choice(String cell, Class<E> type, String column) {
        var text = required(cell, column);
        try {
            return Enum.valueOf(type, text.toUpperCase(Locale.ROOT).replaceAll("[\\s-]+", "_"));
        } catch (IllegalArgumentException e) {
            throw new ImportResult.RowProblem(column + " '" + text + "' must be one of " + Arrays.stream(type.getEnumConstants())
                    .map(constant -> constant.name().replace('_', ' ')).collect(Collectors.joining(", ")));
        }
    }
}
