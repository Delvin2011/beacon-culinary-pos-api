package com.optimumscs.pos.imports;

import com.optimumscs.pos.inventory.InvalidInventoryRequestException;
import com.optimumscs.pos.menu.MealPeriodValidationException;
import com.optimumscs.pos.staff.StaffExceptions;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** T3-4: a service's rule as a row's error: its fields named by the file's columns, in the file's column order. */
class ImportErrorsTest {
    private static final Map<String, String> COLUMNS = ImportErrors.columns(
            "name", "NAME", "startTime", "START", "endTime", "END", "sortOrder", "SORT ORDER");

    @Test
    void fieldErrors_areListedInTheFilesColumnOrder_whateverOrderTheServiceKeeps() {
        var reversed = new LinkedHashMap<String, String>();
        reversed.put("sortOrder", "Must be between 0 and 9999.");
        reversed.put("other", "Something else.");
        reversed.put("endTime", "Required.");
        reversed.put("startTime", "Required.");

        for (var i = 0; i < 20; i++) {
            assertThat(ImportErrors.describe(new MealPeriodValidationException(reversed), COLUMNS))
                    .isEqualTo("START: Required.; END: Required.; SORT ORDER: Must be between 0 and 9999.; other: Something else.");
        }
        assertThat(ImportErrors.describe(new StaffExceptions.Invalid(Map.of("email", "Required.")), COLUMNS))
                .isEqualTo("email: Required.");
    }

    @Test
    void aRuleIsItsMessage_andAnythingElseIsNotARule() {
        assertThat(ImportErrors.describe(new InvalidInventoryRequestException("countSheetCategoryId does not exist."), COLUMNS))
                .isEqualTo("countSheetCategoryId does not exist.");
        assertThat(ImportErrors.describe(new IllegalStateException("database said no"), COLUMNS)).isNull();
    }
}
