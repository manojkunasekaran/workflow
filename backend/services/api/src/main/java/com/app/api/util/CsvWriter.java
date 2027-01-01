package com.app.api.util;

import com.app.common.exception.ValidationException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Bounded RFC 4180 CSV builder for insight exports.
 * Formula-like text is neutralized before quoting for spreadsheet consumers.
 */
public final class CsvWriter {

    private static final DateTimeFormatter ISO_INSTANT =
            DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC);
    static final int MAX_EXPORT_BYTES = 8 * 1024 * 1024;
    private static final int MAX_BODY_CHARACTERS = MAX_EXPORT_BYTES - 3;
    private final StringBuilder body = new StringBuilder();
    private boolean rejected;

    private CsvWriter() {
    }

    public static CsvWriter create() {
        return new CsvWriter();
    }

    public CsvWriter header(String... columns) {
        return row(columns);
    }

    public CsvWriter row(String... values) {
        ensureUsable();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) append(',');
            appendCell(values[i]);
        }
        append('\n');
        return this;
    }

    public byte[] toUtf8BytesWithBom() {
        ensureUsable();
        // The body is already character-bounded. UTF-8 conversion can allocate
        // at most three bytes per UTF-16 code unit; enforce the exact byte limit,
        // including the BOM, before returning. No caller-derived array arithmetic.
        byte[] encoded = ("\uFEFF" + body).getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_EXPORT_BYTES) failLimit();
        return encoded;
    }

    @Override
    public String toString() {
        ensureUsable();
        return body.toString();
    }

    public static String formatInstant(Instant instant) {
        if (instant == null) {
            return "";
        }
        return ISO_INSTANT.format(instant);
    }

    public static String formatLong(long value) {
        return Long.toString(value);
    }

    private void appendCell(String value) {
        if (value == null) return;
        // Check before scanning or allocating escaped copies.
        if (value.length() > MAX_BODY_CHARACTERS - body.length()) failLimit();
        boolean neutralize = formulaLike(value);
        boolean mustQuote = neutralize || value.indexOf(',') >= 0
                || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0;
        if (mustQuote) append('"');
        if (neutralize) append('\'');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '"') append('"');
            append(ch);
        }
        if (mustQuote) append('"');
    }

    private void append(char ch) {
        if (body.length() >= MAX_BODY_CHARACTERS) failLimit();
        body.append(ch);
    }

    private static boolean formulaLike(String value) {
        if (value.isEmpty()) return false;
        // Control prefixes can make spreadsheet import treat subsequent text as
        // an expression. Also inspect the first non-space code point.
        int i = 0;
        while (i < value.length()) {
            char ch = value.charAt(i);
            if (ch == '\t' || ch == '\r' || ch == '\n' || Character.isISOControl(ch)
                    || (ch != '\uFEFF' && Character.getType(ch) == Character.FORMAT)) return true;
            if (!Character.isWhitespace(ch) && !Character.isSpaceChar(ch) && ch != '\uFEFF') break;
            i++;
        }
        if (i == value.length()) return false;
        char first = value.charAt(i);
        if (first == '-' && i == 0 && canonicalSignedLong(value)) return false;
        return first == '=' || first == '+' || first == '-' || first == '@'
                || first == '\uFF1D' || first == '\uFF0B' || first == '\uFF0D' || first == '\uFF20';
    }

    private static boolean canonicalSignedLong(String value) {
        // Preserve server-generated signed integer metrics without allowing
        // arbitrary minus-prefixed expressions or expensive regex parsing.
        if (value.length() > 20) return false;
        try { return Long.toString(Long.parseLong(value)).equals(value); }
        catch (NumberFormatException ignored) { return false; }
    }

    private void ensureUsable() {
        if (rejected) throw new ValidationException("CSV export exceeds the size limit");
    }

    private void failLimit() {
        rejected = true; // never return a partially built export
        throw new ValidationException("CSV export exceeds the size limit");
    }
}
