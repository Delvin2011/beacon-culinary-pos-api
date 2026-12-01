package com.optimumscs.pos.imports;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * T3-4: a customer's CSV file, read for an import. UTF-8 with or without a byte order mark (anything else is refused
 * with how to save it from Excel); the separator is whichever of comma, semicolon or tab appears most often in the
 * header row outside quotes (comma on a tie); double-quoted cells may hold the separator, quotes ("") and line breaks.
 * Rows whose cells are all blank are skipped. A row's number is the file line it starts on, the header being row 1,
 * so it matches what the customer sees in Excel. At most {@link #MAX_BYTES} bytes and {@link #MAX_ROWS} rows.
 */
public final class CsvFile {
    public static final int MAX_BYTES = 1024 * 1024;
    public static final int MAX_ROWS = 5000;

    /** A data row: its number in the file and its cells, trimmed. */
    public record Row(int number, List<String> cells) {
        /** The cell under that column, or "" when the column is absent or the row is short. */
        public String cell(Integer column) {
            return column == null || column >= cells.size() ? "" : cells.get(column);
        }
    }

    /** The whole file can't be read; nothing in it was looked at. */
    public static final class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    private final char separator;
    private final List<String> header;
    private final List<Row> rows;

    private CsvFile(char separator, List<String> header, List<Row> rows) {
        this.separator = separator;
        this.header = header;
        this.rows = rows;
    }

    public static CsvFile read(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new Refused("The file is empty.");
        }
        if (bytes.length > MAX_BYTES) {
            throw new Refused("The file is larger than 1 MB. Split it into smaller files.");
        }
        var text = decode(bytes);
        var separator = separatorOf(firstLine(text));
        var records = split(text, separator);
        var nonBlank = records.stream().filter(record -> !record.blank()).toList();
        if (nonBlank.isEmpty()) {
            throw new Refused("The file is empty.");
        }
        var header = nonBlank.get(0).cells().stream().map(CsvFile::normalize).toList();
        var rows = nonBlank.subList(1, nonBlank.size()).stream()
                .map(record -> new Row(record.line(), record.cells()))
                .toList();
        if (rows.isEmpty()) {
            throw new Refused("The file has a header row but no rows under it.");
        }
        if (rows.size() > MAX_ROWS) {
            throw new Refused("The file has " + rows.size() + " rows; the limit is " + MAX_ROWS
                    + ". Split it into smaller files.");
        }
        return new CsvFile(separator, header, rows);
    }

    public char separator() {
        return separator;
    }

    public List<Row> rows() {
        return rows;
    }

    /** The index of the first header cell matching one of the names (compared as {@link #normalize} leaves them), or null. */
    public Integer column(String... names) {
        for (var name : names) {
            var index = header.indexOf(normalize(name));
            if (index >= 0) {
                return index;
            }
        }
        return null;
    }

    /** Upper case, letters and digits only: "Selling Price VAT Incl", "SELLING_PRICE_VAT_INCL" and "selling price (vat incl)" match. */
    public static String normalize(String cell) {
        return cell.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    private static String decode(byte[] bytes) {
        try {
            var text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return text.startsWith("﻿") ? text.substring(1) : text;
        } catch (CharacterCodingException e) {
            throw new Refused("The file isn't UTF-8. In Excel, use Save As and choose \"CSV UTF-8 (Comma delimited)\".");
        }
    }

    private static String firstLine(String text) {
        var end = text.indexOf('\n');
        return end < 0 ? text : text.substring(0, end);
    }

    /** The most frequent of comma, semicolon and tab outside quotes; comma when none or on a tie. */
    static char separatorOf(String headerLine) {
        int commas = 0;
        int semicolons = 0;
        int tabs = 0;
        var quoted = false;
        for (var c : headerLine.toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted) {
                switch (c) {
                    case ',' -> commas++;
                    case ';' -> semicolons++;
                    case '\t' -> tabs++;
                    default -> { }
                }
            }
        }
        if (semicolons > commas && semicolons >= tabs) {
            return ';';
        }
        if (tabs > commas && tabs > semicolons) {
            return '\t';
        }
        return ',';
    }

    private record Record(int line, List<String> cells) {
        boolean blank() {
            return cells.stream().allMatch(String::isEmpty);
        }
    }

    private static List<Record> split(String text, char separator) {
        var records = new ArrayList<Record>();
        var cells = new ArrayList<String>();
        var cell = new StringBuilder();
        var quoted = false;
        var line = 1;
        var recordLine = 1;
        for (var i = 0; i < text.length(); i++) {
            var c = text.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    if (c == '\n') {
                        line++;
                    }
                    cell.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == separator) {
                cells.add(cell.toString().strip());
                cell.setLength(0);
            } else if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                cells.add(cell.toString().strip());
                cell.setLength(0);
                records.add(new Record(recordLine, List.copyOf(cells)));
                cells.clear();
                line++;
                recordLine = line;
            } else {
                cell.append(c);
            }
        }
        if (cell.length() > 0 || !cells.isEmpty()) {
            cells.add(cell.toString().strip());
            records.add(new Record(recordLine, List.copyOf(cells)));
        }
        return records;
    }
}
