package com.optimumscs.pos.imports;

import java.util.List;

/**
 * T3-4: one kind of data a customer can load from CSV. Every row goes through the service the back-office screen
 * uses, inside the run's transaction; the importer only reads cells, finds the record a row's natural key matches,
 * and decides create, update, unchanged or skipped. Rows absent from the file are never touched.
 */
interface Importer {
    /** The path segment and audit name: locations, meal-periods, stock-items, menu-items, recipes, staff. */
    String type();

    /** The template: the header row, then two example rows. */
    List<List<String>> template();

    /** Every row of the file, into the result. {@code apply} is false for a validation (rolled back regardless). */
    void run(CsvFile file, ImportResult result, boolean apply);
}
