package com.optimumscs.pos.imports;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** T3-4: prices and quantities with a dot or a comma decimal, spaces as thousands separators and an optional R. */
class CsvNumbersTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "45|45",
            "45.00|45.00",
            "45,00|45.00",
            "0.140|0.140",
            "0,140|0.140",
            ",5|0.5",
            "R 28,50|28.50",
            "r12.5|12.5",
            "1 250,00|1250.00",
            "1 250.00|1250.00",
            "12 345 678|12345678",
            "-3,5|-3.5",
            "1,250|1.250",
    })
    void numbersAreRead(String raw, String expected) {
        var parsed = CsvNumbers.parse(raw);

        assertThat(parsed.ok()).as(raw).isTrue();
        assertThat(parsed.value()).isEqualByComparingTo(new BigDecimal(expected));
        assertThat(parsed.value().scale()).isEqualTo(new BigDecimal(expected).scale());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1,250.00", "1.250,00"})
    void aDotAndACommaTogether_areRefusedAsAmbiguous(String raw) {
        var parsed = CsvNumbers.parse(raw);

        assertThat(parsed.ok()).isFalse();
        assertThat(parsed.problem()).contains("both a dot and a comma");
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "12a", "1 25", "12 3456", "1..2", "R", "12,", "--1", "1e3"})
    void otherTextIsNotANumber(String raw) {
        var parsed = CsvNumbers.parse(raw);

        assertThat(parsed.ok()).as(raw).isFalse();
        assertThat(parsed.problem()).isEqualTo("'" + raw + "' isn't a number");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void aBlankCellIsMissing(String raw) {
        assertThat(CsvNumbers.parse(raw).problem()).isEqualTo("is missing");
        assertThat(CsvNumbers.parse(null).problem()).isEqualTo("is missing");
    }
}
