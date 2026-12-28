# ADR 0003: Money as integer minor units, carried as digit strings

* Status: accepted
* Date: 2026-12-24

## Decision

* Amounts are `BIGINT` minor units in PostgreSQL and `long` in Java. Arithmetic uses
  `Math.addExact` and `Math.subtractExact`, so an overflow throws instead of wrapping.
* The `currencies` table holds the scale of each currency: USD, EUR and GBP have 2, JPY has 0.
  Formatting and parsing use that scale. Money never passes through a floating-point type.
* The API carries amounts as strings of decimal digits in minor units (`"1050"` is 10.50 USD).
  JavaScript numbers lose precision above 2^53. Strings also make the unit explicit at every
  boundary. The web client parses and formats with string arithmetic in `src/lib/money.ts`.
* A transfer amount is from 1 to 100,000,000,000 minor units. The API, the domain and a database
  `CHECK` all enforce this. Property tests (jqwik) cover the bounds and the parse/format round trip.
* Transfers are same-currency only. No FX is implemented.
