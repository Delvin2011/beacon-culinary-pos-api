package com.optimumscs.pos.imports;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/**
 * T3-4: prices and quantities as South African spreadsheets write them. One decimal mark, a dot or a comma ("12.50",
 * "12,50"); spaces (also non-breaking ones) only as thousands separators ("1 250,00"); an optional leading "R" and a
 * minus sign. A value with both a dot and a comma ("1,250.00") is refused: it can't be told apart from "1.250,00".
 */
public final class CsvNumbers {
    private static final Pattern GROUPED = Pattern.compile("-?\\d{1,3}( \\d{3})+([.,]\\d+)?");
    private static final Pattern PLAIN = Pattern.compile("-?\\d+([.,]\\d+)?|-?[.,]\\d+");

    private CsvNumbers() {
    }

    /** The number, or why the cell isn't one (the cell is not blank). */
    public record Parsed(BigDecimal value, String problem) {
        public boolean ok() {
            return value != null;
        }
    }

    public static Parsed parse(String raw) {
        var text = raw == null ? "" : raw.replace(' ', ' ').replace(' ', ' ').strip();
        if (text.isEmpty()) {
            return new Parsed(null, "is missing");
        }
        if (text.charAt(0) == 'R' || text.charAt(0) == 'r') {
            text = text.substring(1).strip();
        }
        if (text.indexOf('.') >= 0 && text.indexOf(',') >= 0) {
            return new Parsed(null, "'" + raw.strip() + "' has both a dot and a comma: use one decimal mark, e.g. 1250.00");
        }
        if (!GROUPED.matcher(text).matches() && !PLAIN.matcher(text).matches()) {
            return new Parsed(null, "'" + raw.strip() + "' isn't a number");
        }
        return new Parsed(new BigDecimal(text.replace(" ", "").replace(',', '.')), null);
    }
}
