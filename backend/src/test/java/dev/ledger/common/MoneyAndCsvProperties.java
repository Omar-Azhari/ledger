package dev.ledger.common;

import dev.ledger.transfers.RequestHasher;
import dev.ledger.transfers.TransferCommand;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;
import net.jqwik.api.constraints.StringLength;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Property-based tests for money parsing, CSV safety and request hashing. */
class MoneyAndCsvProperties {

    @Property
    void plainThenParseDecimalRoundTrips(@ForAll @LongRange(min = 1, max = Money.MAX_TRANSFER_MINOR) long minor,
                                         @ForAll @IntRange(min = 0, max = 2) int scale) {
        String text = Money.plain(minor, scale);
        assertThat(Money.parseDecimal(text, scale)).isEqualTo(minor);
    }

    @Property
    void transferAmountAcceptsExactlyTheValidRange(@ForAll @LongRange(min = -1_000, max = Money.MAX_TRANSFER_MINOR + 1_000) long value) {
        String raw = Long.toString(value);
        if (value >= 1 && value <= Money.MAX_TRANSFER_MINOR) {
            assertThat(Money.parseTransferAmount(raw, "amountMinor")).isEqualTo(value);
        } else {
            assertThatThrownBy(() -> Money.parseTransferAmount(raw, "amountMinor")).isInstanceOf(ApiException.class);
        }
    }

    @Property
    void transferAmountRejectsNonDigitInput(@ForAll("junkAmounts") String raw) {
        assertThatThrownBy(() -> Money.parseTransferAmount(raw, "amountMinor")).isInstanceOf(ApiException.class);
    }

    @Provide
    Arbitrary<String> junkAmounts() {
        return Arbitraries.oneOf(
                Arbitraries.longs().between(1, 1_000_000).map(v -> v + ".5"),
                Arbitraries.longs().between(1, 1_000_000).map(v -> "-" + v),
                Arbitraries.longs().between(1, 1_000_000).map(v -> " " + v),
                Arbitraries.longs().between(1, 1_000_000).map(v -> v + "e2"),
                Arbitraries.strings().withCharRange('a', 'z').ofMinLength(1).ofMaxLength(12),
                Arbitraries.just("1".repeat(16)),
                Arbitraries.just(""));
    }

    @Property
    void safeCellNeverStartsWithAFormulaCharacter(@ForAll @StringLength(max = 40) String value) {
        String cell = Csv.safeCell(value);
        String unquoted = cell.startsWith("\"") ? cell.substring(1) : cell;
        assertThat(unquoted).doesNotStartWith("=").doesNotStartWith("+").doesNotStartWith("-").doesNotStartWith("@")
                .doesNotStartWith("\t").doesNotStartWith("\r");
    }

    @Property
    void csvRowsParseBackToTheSameCells(@ForAll("cells") List<String> cells) throws Csv.ParseException {
        String row = Csv.row(cells.toArray(String[]::new));
        List<Csv.Record> parsed = Csv.parse(row);
        assertThat(parsed).hasSize(1);
        // Generated cells never start with an apostrophe, so a leading one was added by safeCell.
        List<String> back = parsed.get(0).cells().stream().map(c -> c.startsWith("'") ? c.substring(1) : c).toList();
        assertThat(back).isEqualTo(cells);
    }

    @Provide
    Arbitrary<List<String>> cells() {
        Arbitrary<String> cell = Arbitraries.strings()
                .withChars("abcXYZ019 ,\"=+-@;:'")
                .ofMinLength(1)
                .ofMaxLength(12)
                .filter(s -> !s.startsWith("'"));
        return cell.list().ofMinSize(1).ofMaxSize(6);
    }

    @Property
    void requestHashChangesWhenAnyTermChanges(@ForAll @LongRange(min = 1, max = 1_000_000) long amount,
                                              @ForAll @StringLength(min = 0, max = 20) String memo) {
        UUID src = UUID.fromString("00000000-0000-7000-8000-000000000001");
        UUID dst = UUID.fromString("00000000-0000-7000-8000-000000000002");
        TransferCommand base = new TransferCommand("TRANSFER", src, dst, "USD", amount, memo, null, "key-00000001");
        String h = RequestHasher.hash(base);
        assertThat(RequestHasher.hash(base)).isEqualTo(h);
        assertThat(RequestHasher.hash(new TransferCommand("TRANSFER", src, dst, "USD", amount + 1, memo, null, "key-00000001"))).isNotEqualTo(h);
        assertThat(RequestHasher.hash(new TransferCommand("TRANSFER", dst, src, "USD", amount, memo, null, "key-00000001"))).isNotEqualTo(h);
        assertThat(RequestHasher.hash(new TransferCommand("TRANSFER", src, dst, "EUR", amount, memo, null, "key-00000001"))).isNotEqualTo(h);
        assertThat(RequestHasher.hash(new TransferCommand("TRANSFER", src, dst, "USD", amount, memo + "x", null, "key-00000001"))).isNotEqualTo(h);
    }

    @Example
    void hashFieldsAreLengthPrefixedSoBoundariesCannotShift() {
        UUID src = UUID.fromString("00000000-0000-7000-8000-000000000001");
        UUID dst = UUID.fromString("00000000-0000-7000-8000-000000000002");
        String a = RequestHasher.hash(new TransferCommand("TRANSFER", src, dst, "USD", 1, "ab", "c", "key-00000001"));
        String b = RequestHasher.hash(new TransferCommand("TRANSFER", src, dst, "USD", 1, "a", "bc", "key-00000001"));
        assertThat(a).isNotEqualTo(b);
    }

    @Example
    void csvParserHandlesQuotesNewlinesAndRejectsControlCharacters() throws Csv.ParseException {
        List<Csv.Record> r = Csv.parse("a,\"b,\"\"c\"\"\nd\",e\r\nf,g,h\r\n");
        assertThat(r).hasSize(2);
        assertThat(r.get(0).cells()).containsExactly("a", "b,\"c\"\nd", "e");
        assertThat(r.get(1).lineNo()).isEqualTo(3);
        assertThatThrownBy(() -> Csv.parse("a,b\u0001,c\n")).isInstanceOf(Csv.ParseException.class);
        assertThatThrownBy(() -> Csv.parse("a,\"unterminated\n")).isInstanceOf(Csv.ParseException.class);
    }
}
