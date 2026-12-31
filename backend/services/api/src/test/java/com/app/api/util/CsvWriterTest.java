package com.app.api.util;

import com.app.common.exception.ValidationException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class CsvWriterTest {
    @Test
    void preservesOriginalEscapesBomUtf8AndIntegerMetrics() {
        var csv = CsvWriter.create().header("name", "value")
                .row("日本語,hello", "\"quoted\"")
                .row("line\nbreak", null)
                .row("metric", CsvWriter.formatLong(Long.MIN_VALUE));
        String expected = "name,value\n\"日本語,hello\",\"\"\"quoted\"\"\"\n\"line\nbreak\",\nmetric,-9223372036854775808\n";
        assertEquals(expected, csv.toString());
        assertArrayEquals(("\uFEFF" + expected).getBytes(StandardCharsets.UTF_8), csv.toUtf8BytesWithBom());
    }

    @Test
    void neutralizesSpreadsheetFormulaAndLeadingControlTextBeforeEscaping() {
        var csv = CsvWriter.create().row("=SUM(1,2)", "+1+2", "-1+2", "@SUM(A1)", " \t=1", "\r=1", " \uFEFF=1");
        assertEquals("\"'=SUM(1,2)\",\"'+1+2\",\"'-1+2\",\"'@SUM(A1)\",\"' \t=1\",\"'\r=1\",\"' \uFEFF=1\"\n", csv.toString());
        assertEquals("-123,123,plain text\n", CsvWriter.create().row("-123", "123", "plain text").toString());
        assertEquals("\"'\uFF1D1+2\",\"'\u200B=1\"\n", CsvWriter.create().row("\uFF1D1+2", "\u200B=1").toString());
    }

    @Test
    void acceptsExactByteLimitAndRejectsNextRowRatherThanTruncating() {
        var csv = CsvWriter.create().row("a".repeat(CsvWriter.MAX_EXPORT_BYTES - 4));
        assertEquals(CsvWriter.MAX_EXPORT_BYTES, csv.toUtf8BytesWithBom().length);
        assertThrows(ValidationException.class, () -> csv.row("x"));
        assertThrows(ValidationException.class, csv::toUtf8BytesWithBom);
        assertThrows(ValidationException.class, csv::toString);
    }

    @Test
    void rejectsOversizedInputAndQuoteExpansionBeforeReturningPartialCsv() {
        var oversized = CsvWriter.create();
        assertThrows(ValidationException.class, () -> oversized.row("a".repeat(CsvWriter.MAX_EXPORT_BYTES)));
        assertThrows(ValidationException.class, oversized::toUtf8BytesWithBom);
        var quoted = CsvWriter.create();
        assertThrows(ValidationException.class, () -> quoted.row("\"".repeat(CsvWriter.MAX_EXPORT_BYTES / 2)));
        assertThrows(ValidationException.class, quoted::toString);
    }

    @Test
    void enforcesActualMultibyteLimitIncludingBomAndNewline() {
        var csv = CsvWriter.create().row("€".repeat(CsvWriter.MAX_EXPORT_BYTES / 3));
        assertThrows(ValidationException.class, csv::toUtf8BytesWithBom);
        assertThrows(ValidationException.class, csv::toUtf8BytesWithBom);
    }
}
