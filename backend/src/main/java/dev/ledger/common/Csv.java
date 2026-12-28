package dev.ledger.common;

import java.util.ArrayList;
import java.util.List;

/**
 * Minimal RFC 4180 CSV writer and reader.
 *
 * <p>The writer neutralises spreadsheet formula injection (OWASP "CSV injection"): any cell that
 * begins with {@code = + - @}, tab or carriage return is prefixed with an apostrophe so Excel,
 * LibreOffice and Sheets treat it as text. Amount columns are written as unsigned decimals in
 * separate debit and credit columns, so legitimate numbers never need the prefix.
 */
public final class Csv {

    private Csv() {
    }

    public static String safeCell(String value) {
        if (value == null) {
            return "";
        }
        String v = value;
        if (!v.isEmpty()) {
            char first = v.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                v = "'" + v;
            }
        }
        boolean quote = v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0;
        if (quote) {
            v = '"' + v.replace("\"", "\"\"") + '"';
        }
        return v;
    }

    public static String row(String... cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(safeCell(cells[i]));
        }
        return sb.append("\r\n").toString();
    }

    /** A parsed record with its 1-based physical line number (the header is line 1). */
    public record Record(int lineNo, List<String> cells) {
    }

    public static final class ParseException extends Exception {
        private final int lineNo;

        public ParseException(int lineNo, String message) {
            super(message);
            this.lineNo = lineNo;
        }

        public int lineNo() {
            return lineNo;
        }
    }

    /**
     * Parses CSV text. Quoted fields may contain commas, quotes ({@code ""}) and line breaks.
     * Control characters other than tab, CR and LF are rejected.
     */
    public static List<Record> parse(String text) throws ParseException {
        List<Record> out = new ArrayList<>();
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean inQuotes = false;
        boolean fieldStarted = false;
        int line = 1;
        int recordStart = 1;
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\r' && c != '\n') {
                throw new ParseException(line, "Control character U+" + String.format("%04X", (int) c) + " is not allowed.");
            }
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i += 2;
                        continue;
                    }
                    inQuotes = false;
                    i++;
                    continue;
                }
                if (c == '\n') {
                    line++;
                }
                cell.append(c);
                i++;
                continue;
            }
            if (c == '"') {
                if (fieldStarted && cell.length() > 0) {
                    throw new ParseException(line, "Unexpected quote inside an unquoted field.");
                }
                inQuotes = true;
                fieldStarted = true;
                i++;
            } else if (c == ',') {
                cells.add(cell.toString());
                cell.setLength(0);
                fieldStarted = false;
                i++;
            } else if (c == '\r' || c == '\n') {
                cells.add(cell.toString());
                cell.setLength(0);
                fieldStarted = false;
                if (!(cells.size() == 1 && cells.get(0).isEmpty())) {
                    out.add(new Record(recordStart, List.copyOf(cells)));
                }
                cells.clear();
                if (c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') {
                    i++;
                }
                i++;
                line++;
                recordStart = line;
            } else {
                cell.append(c);
                fieldStarted = true;
                i++;
            }
        }
        if (inQuotes) {
            throw new ParseException(recordStart, "Unterminated quoted field.");
        }
        if (fieldStarted || !cells.isEmpty() || cell.length() > 0) {
            cells.add(cell.toString());
            if (!(cells.size() == 1 && cells.get(0).isEmpty())) {
                out.add(new Record(recordStart, List.copyOf(cells)));
            }
        }
        return out;
    }
}
