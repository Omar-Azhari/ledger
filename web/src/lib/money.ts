// Money is carried as minor-unit digit strings and handled with BigInt only. Floating point never
// touches an amount: parsing, formatting and arithmetic are all exact.

export const MAX_TRANSFER_MINOR = 100_000_000_000n;

const MINUS = "\u2212";

function groupDigits(digits: string): string {
  return digits.replace(/\B(?=(\d{3})+(?!\d))/g, ",");
}

export function toBigInt(minor: string | bigint | number | null | undefined): bigint {
  if (minor === null || minor === undefined || minor === "") return 0n;
  if (typeof minor === "bigint") return minor;
  if (typeof minor === "number") {
    if (!Number.isSafeInteger(minor)) throw new Error("unsafe integer amount");
    return BigInt(minor);
  }
  if (!/^-?\d+$/.test(minor)) throw new Error(`not a minor-unit amount: ${minor}`);
  return BigInt(minor);
}

/** Formats minor units for display, e.g. 123456 with scale 2 gives "1,234.56". */
export function formatMinor(
  minor: string | bigint | number | null | undefined,
  scale: number,
  options: { sign?: "auto" | "always" | "never" } = {},
): string {
  const value = toBigInt(minor);
  const negative = value < 0n;
  const abs = negative ? -value : value;
  const base = 10n ** BigInt(scale);
  const whole = groupDigits((abs / base).toString());
  const frac = scale > 0 ? "." + (abs % base).toString().padStart(scale, "0") : "";
  const sign = options.sign ?? "auto";
  const prefix = negative && sign !== "never" ? MINUS : sign === "always" && value > 0n ? "+" : "";
  return prefix + whole + frac;
}

/** Plain machine form for inputs: "1234.56". */
export function plainMinor(minor: string | bigint, scale: number): string {
  return formatMinor(minor, scale, { sign: "never" }).replace(/,/g, "");
}

export type ParseResult = { ok: true; minor: string } | { ok: false; error: string };

/**
 * Parses an operator-typed amount in major units ("1,250.00", "1250", "0.5") into minor units.
 * Rejects signs, exponents, too many decimals, zero and values above the sandbox limit.
 */
export function parseMajor(input: string, scale: number): ParseResult {
  const text = input.trim();
  if (text === "") return { ok: false, error: "Enter an amount." };
  if (/^[-+]/.test(text)) return { ok: false, error: "Enter a positive amount without a sign." };
  const grouped = /^\d{1,3}(,\d{3})+(\.\d*)?$/;
  const plain = /^\d+(\.\d*)?$/;
  if (!grouped.test(text) && !plain.test(text)) {
    return { ok: false, error: "Use digits with an optional decimal point, for example 1,250.00." };
  }
  const [wholeRaw = "0", fracRaw = ""] = text.replace(/,/g, "").split(".");
  if (fracRaw.length > scale) {
    return {
      ok: false,
      error: scale === 0 ? "This currency has no minor unit; enter a whole number." : `Use at most ${scale} decimal places.`,
    };
  }
  const digits = (wholeRaw + fracRaw.padEnd(scale, "0")).replace(/^0+(?=\d)/, "");
  if (digits.length > 16) return { ok: false, error: "Amount is above the sandbox limit." };
  const minor = BigInt(digits);
  if (minor <= 0n) return { ok: false, error: "Amount must be greater than zero." };
  if (minor > MAX_TRANSFER_MINOR) {
    return { ok: false, error: `Amount is above the sandbox limit of ${formatMinor(MAX_TRANSFER_MINOR, scale)}.` };
  }
  return { ok: true, minor: minor.toString() };
}

export function sumMinor(values: Array<string | bigint>): bigint {
  return values.reduce<bigint>((acc, v) => acc + toBigInt(v), 0n);
}
