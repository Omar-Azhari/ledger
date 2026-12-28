package dev.ledger.reconciliation;

import dev.ledger.common.ApiException;
import dev.ledger.common.Csv;
import dev.ledger.common.Currencies;
import dev.ledger.common.Money;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Strict statement parser. File-level problems (size, encoding, CSV syntax, header, row count)
 * reject the whole file with 4xx. Row-level problems are collected per line and the remaining
 * valid rows are still imported, so one bad row does not hide the rest of the evidence.
 */
public final class StatementParser {

    private static final Pattern REFERENCE = Pattern.compile("^[A-Z0-9-]{1,40}$");

    public record ParsedLine(int lineNo, LocalDate valueDate, String reference, String description, String currency,
                             long amountMinor) {
    }

    public record RowError(int lineNo, String field, String message) {
    }

    public record Result(List<ParsedLine> lines, List<RowError> errors, int dataRows) {
    }

    private StatementParser() {
    }

    public static String decode(byte[] bytes, int maxBytes) {
        if (bytes.length == 0) {
            throw ApiException.unprocessable("FILE_EMPTY", "The file is empty.");
        }
        if (bytes.length > maxBytes) {
            throw new ApiException(org.springframework.http.HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Statements are limited to " + (maxBytes / 1024) + " KiB.");
        }
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            return text.startsWith("\uFEFF") ? text.substring(1) : text;
        } catch (CharacterCodingException e) {
            throw ApiException.unprocessable("ENCODING_INVALID", "The file is not valid UTF-8. Export it as UTF-8 CSV.");
        }
    }

    public static Result parse(String text, StatementFormat format, Currencies currencies, int maxRows) {
        List<Csv.Record> records;
        try {
            records = Csv.parse(text);
        } catch (Csv.ParseException e) {
            throw ApiException.unprocessable("CSV_MALFORMED", "Line " + e.lineNo() + ": " + e.getMessage());
        }
        if (records.isEmpty()) {
            throw ApiException.unprocessable("FILE_EMPTY", "The file has no header row.");
        }
        List<String> header = records.get(0).cells().stream().map(s -> s.trim().toLowerCase(Locale.ROOT)).toList();
        if (!header.equals(format.header())) {
            throw ApiException.unprocessable("HEADER_INVALID", "Expected header \"" + String.join(",", format.header())
                    + "\" for " + format.label() + ", found \"" + String.join(",", header) + "\".");
        }
        int dataRows = records.size() - 1;
        if (dataRows > maxRows) {
            throw ApiException.unprocessable("TOO_MANY_ROWS", "The file has " + dataRows + " rows; the limit is " + maxRows + ".");
        }
        int cDate = format.column("valueDate", header);
        int cRef = format.column("reference", header);
        int cDesc = format.column("description", header);
        int cAmount = format.column("amount", header);
        int cCcy = format.column("currency", header);
        int cEmpty = format.column("mustBeEmpty", header);

        List<ParsedLine> lines = new ArrayList<>();
        List<RowError> errors = new ArrayList<>();
        for (int i = 1; i < records.size(); i++) {
            Csv.Record r = records.get(i);
            int line = r.lineNo();
            List<String> cells = r.cells();
            if (cells.size() != header.size()) {
                errors.add(new RowError(line, null, "Expected " + header.size() + " columns, found " + cells.size() + "."));
                continue;
            }
            List<RowError> rowErrors = new ArrayList<>();
            LocalDate date = null;
            try {
                date = LocalDate.parse(cells.get(cDate).trim(), format.dateFormat());
            } catch (DateTimeParseException e) {
                rowErrors.add(new RowError(line, format.mapping().get("valueDate"), "Not a valid date for this format."));
            }
            String ref = cells.get(cRef).trim().toUpperCase(Locale.ROOT);
            if (!ref.isEmpty() && !REFERENCE.matcher(ref).matches()) {
                rowErrors.add(new RowError(line, format.mapping().get("reference"), "Use up to 40 letters, digits or hyphens."));
            }
            String desc = cells.get(cDesc).trim();
            if (desc.length() > 140) {
                rowErrors.add(new RowError(line, format.mapping().get("description"), "Longer than 140 characters."));
            }
            String ccy = cells.get(cCcy).trim().toUpperCase(Locale.ROOT);
            long amount = -1;
            if (!currencies.exists(ccy)) {
                rowErrors.add(new RowError(line, format.mapping().get("currency"), "Unsupported currency \"" + truncate(ccy) + "\"."));
            } else {
                amount = Money.parseDecimal(cells.get(cAmount), currencies.scale(ccy));
                if (amount <= 0) {
                    rowErrors.add(new RowError(line, format.mapping().get("amount"), "Must be a positive decimal with at most "
                            + currencies.scale(ccy) + " decimal place(s)."));
                } else if (amount > Money.MAX_TRANSFER_MINOR) {
                    rowErrors.add(new RowError(line, format.mapping().get("amount"), "Exceeds the sandbox limit."));
                }
            }
            if (cEmpty >= 0 && !cells.get(cEmpty).trim().isEmpty()) {
                rowErrors.add(new RowError(line, format.mapping().get("mustBeEmpty"),
                        "Debit lines are not supported by this mapping; only settlement credits are reconciled."));
            }
            if (rowErrors.isEmpty()) {
                lines.add(new ParsedLine(line, date, ref.isEmpty() ? null : ref, desc.isEmpty() ? "(no description)" : desc, ccy, amount));
            } else {
                errors.addAll(rowErrors);
            }
        }
        return new Result(lines, errors, dataRows);
    }

    private static String truncate(String s) {
        return s.length() > 12 ? s.substring(0, 12) + "…" : s;
    }

    public static String safeFileName(String name) {
        if (name == null || name.isBlank()) {
            return "statement.csv";
        }
        String base = name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        base = base.replaceAll("[^A-Za-z0-9._-]", "_");
        if (base.length() > 120) {
            base = base.substring(base.length() - 120);
        }
        return base.isEmpty() ? "statement.csv" : base;
    }
}
