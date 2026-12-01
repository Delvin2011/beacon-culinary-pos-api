package com.optimumscs.pos.imports;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * T3-4: how a customer's CSV file is read. UTF-8 with or without a BOM; comma, semicolon or tab separated; quoted
 * cells; row numbers as Excel shows them; blank rows skipped; the size and row limits; anything else refused whole.
 */
class CsvFileTest {
    @Test
    void aCommaFile_isReadWithHeaderLookupAndExcelRowNumbers() {
        var file = CsvFile.read(utf8("ITEM,SELLING PRICE VAT INCL,DTAB\r\nToasted cheese,45.00,TOASTIES\r\n\r\nCoffee,\"28,50\",HOT DRINKS\r\n"));

        assertThat(file.separator()).isEqualTo(',');
        assertThat(file.column("Item")).isEqualTo(0);
        assertThat(file.column("selling_price_vat_incl")).isEqualTo(1);
        assertThat(file.column("Department", "DTAB")).isEqualTo(2);
        assertThat(file.column("POPUPS")).isNull();
        assertThat(file.rows()).extracting(CsvFile.Row::number).containsExactly(2, 4);
        assertThat(file.rows().get(1).cell(1)).isEqualTo("28,50");
        assertThat(file.rows().get(1).cell(null)).isEmpty();
        assertThat(file.rows().get(1).cell(9)).isEmpty();
    }

    @Test
    void aSemicolonFileWithABom_isRead() {
        var file = CsvFile.read(withBom("NAME;UNIT;COST;COUNT SHEET\nRice;KG;18,99;DRYSTOCK\n"));

        assertThat(file.separator()).isEqualTo(';');
        assertThat(file.rows()).hasSize(1);
        assertThat(file.rows().get(0).cells()).containsExactly("Rice", "KG", "18,99", "DRYSTOCK");
    }

    @Test
    void aTabFile_isRead() {
        var file = CsvFile.read(utf8("NAME\tUNIT\nRice\tKG\n"));

        assertThat(file.separator()).isEqualTo('\t');
        assertThat(file.rows().get(0).cells()).containsExactly("Rice", "KG");
    }

    @Test
    void quotedCells_keepSeparatorsQuotesAndLineBreaks_andTheNextRowKeepsItsLineNumber() {
        var file = CsvFile.read(utf8("ITEM,DESCRIPTION\n\"Burger, beef\",\"Says \"\"hi\"\"\non two lines\"\nChips,plain"));

        assertThat(file.rows().get(0).cells()).containsExactly("Burger, beef", "Says \"hi\"\non two lines");
        assertThat(file.rows()).extracting(CsvFile.Row::number).containsExactly(2, 4);
        assertThat(file.rows().get(1).cells()).containsExactly("Chips", "plain");
    }

    @Test
    void separatorsInsideQuotedHeaderCells_dontCount() {
        assertThat(CsvFile.separatorOf("\"a;b;c\",d,e")).isEqualTo(',');
        assertThat(CsvFile.separatorOf("a;b,c;d")).isEqualTo(';');
        assertThat(CsvFile.separatorOf("single")).isEqualTo(',');
    }

    @Test
    void aFileThatIsNotUtf8_isRefusedWithHowToSaveIt() {
        var latin1 = "NAME\nCrème brûlée\n".getBytes(StandardCharsets.ISO_8859_1);

        assertThatThrownBy(() -> CsvFile.read(latin1)).isInstanceOf(CsvFile.Refused.class)
                .hasMessageContaining("isn't UTF-8").hasMessageContaining("CSV UTF-8");
    }

    @Test
    void emptyFilesAndHeaderOnlyFiles_areRefused() {
        assertThatThrownBy(() -> CsvFile.read(new byte[0])).hasMessage("The file is empty.");
        assertThatThrownBy(() -> CsvFile.read(utf8("\r\n ,, \r\n"))).hasMessage("The file is empty.");
        assertThatThrownBy(() -> CsvFile.read(utf8("NAME,UNIT\r\n"))).hasMessageContaining("no rows under it");
    }

    @Test
    void theSizeAndRowLimits_areEnforced() {
        var big = new byte[CsvFile.MAX_BYTES + 1];
        Arrays.fill(big, (byte) 'a');
        assertThatThrownBy(() -> CsvFile.read(big)).isInstanceOf(CsvFile.Refused.class).hasMessageContaining("1 MB");

        var atLimit = new StringBuilder("NAME\n");
        for (var i = 0; i < CsvFile.MAX_ROWS; i++) {
            atLimit.append("r").append(i).append('\n');
        }
        assertThat(CsvFile.read(utf8(atLimit.toString())).rows()).hasSize(CsvFile.MAX_ROWS);
        atLimit.append("one more\n");
        assertThatThrownBy(() -> CsvFile.read(utf8(atLimit.toString())))
                .hasMessageContaining("5001 rows").hasMessageContaining("limit is 5000");
    }

    @Test
    void cellsAreTrimmed_andARowShorterThanTheHeader_readsBlankCells() {
        var file = CsvFile.read(utf8("A,B,C\n  x  ,y\n"));

        assertThat(file.rows().get(0).cells()).isEqualTo(List.of("x", "y"));
        assertThat(file.rows().get(0).cell(2)).isEmpty();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] withBom(String text) {
        return utf8("﻿" + text);
    }
}
