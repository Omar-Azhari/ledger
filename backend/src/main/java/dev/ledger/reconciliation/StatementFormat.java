package dev.ledger.reconciliation;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Explicit column mappings for supported statement files. Every format is fictional and exists
 * to exercise the importer; none imitates a real bank's export.
 *
 * <ul>
 *   <li>{@code ledger-clearing-v1}: {@code value_date,reference,description,amount,currency};
 *       ISO dates, positive decimal amounts.</li>
 *   <li>{@code partner-export-v2}: {@code Date,Details,Reference,Debit,Credit,Currency};
 *       dd/MM/yyyy dates, settlement amount in Credit, Debit must be empty.</li>
 * </ul>
 */
public record StatementFormat(String id, String label, List<String> header, DateTimeFormatter dateFormat,
                              Map<String, String> mapping) {

    public static final StatementFormat CLEARING_V1 = new StatementFormat("ledger-clearing-v1",
            "Sandbox clearing CSV v1",
            List.of("value_date", "reference", "description", "amount", "currency"),
            DateTimeFormatter.ISO_LOCAL_DATE,
            Map.of("valueDate", "value_date", "reference", "reference", "description", "description",
                    "amount", "amount", "currency", "currency"));

    public static final StatementFormat PARTNER_V2 = new StatementFormat("partner-export-v2",
            "Partner export CSV v2 (credit column)",
            List.of("date", "details", "reference", "debit", "credit", "currency"),
            DateTimeFormatter.ofPattern("dd/MM/uuuu"),
            Map.of("valueDate", "date", "reference", "reference", "description", "details",
                    "amount", "credit", "currency", "currency", "mustBeEmpty", "debit"));

    public static final List<StatementFormat> ALL = List.of(CLEARING_V1, PARTNER_V2);

    public static Optional<StatementFormat> byId(String id) {
        return ALL.stream().filter(f -> f.id().equals(id)).findFirst();
    }

    public int column(String logical, List<String> actualHeader) {
        String name = mapping.get(logical);
        return name == null ? -1 : actualHeader.indexOf(name);
    }
}
