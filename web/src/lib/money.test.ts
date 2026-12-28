import { describe, expect, it } from "vitest";
import { formatMinor, parseMajor, plainMinor, MAX_TRANSFER_MINOR } from "./money";

describe("formatMinor", () => {
  it("formats with grouping and fixed scale", () => {
    expect(formatMinor("123456", 2)).toBe("1,234.56");
    expect(formatMinor("5", 2)).toBe("0.05");
    expect(formatMinor("1500000", 0)).toBe("1,500,000");
    expect(formatMinor("-2500", 2)).toBe("\u221225.00");
    expect(formatMinor("2500", 2, { sign: "always" })).toBe("+25.00");
  });

  it("is exact beyond Number precision", () => {
    expect(formatMinor("9007199254740993", 2)).toBe("90,071,992,547,409.93");
  });

  it("round-trips through parseMajor", () => {
    for (const v of ["1", "99", "100", "123456789", MAX_TRANSFER_MINOR.toString()]) {
      const parsed = parseMajor(plainMinor(v, 2), 2);
      expect(parsed).toEqual({ ok: true, minor: v });
    }
  });
});

describe("parseMajor", () => {
  it("accepts plain and grouped input", () => {
    expect(parseMajor("1,250.00", 2)).toEqual({ ok: true, minor: "125000" });
    expect(parseMajor("1250", 2)).toEqual({ ok: true, minor: "125000" });
    expect(parseMajor("0.5", 2)).toEqual({ ok: true, minor: "50" });
    expect(parseMajor("1500", 0)).toEqual({ ok: true, minor: "1500" });
  });

  it("rejects invalid, zero, negative and oversized input", () => {
    for (const bad of ["", "-1", "+1", "1e3", "1.234", "1,23", "abc", "0", "0.00", "1000000001"]) {
      expect(parseMajor(bad, 2).ok, bad).toBe(false);
    }
    expect(parseMajor("1.5", 0).ok).toBe(false);
  });
});
