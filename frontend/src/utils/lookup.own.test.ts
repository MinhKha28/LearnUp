import { describe, expect, it } from "vitest";

import { lookupOwn } from "@/utils/lookup.own";

const LABELS: Record<string, string> = {
  Active: "Đang hoạt động",
  Pending: "Chờ kích hoạt",
};

describe("lookupOwn", () => {
  it("returns the value of an own key", () => {
    expect(lookupOwn(LABELS, "Active", "Không xác định")).toBe("Đang hoạt động");
    expect(lookupOwn(LABELS, "Pending", "Không xác định")).toBe("Chờ kích hoạt");
  });

  it("returns the fallback for a key the table does not have", () => {
    expect(lookupOwn(LABELS, "Deactivated", "Không xác định")).toBe("Không xác định");
    expect(lookupOwn(LABELS, "active", "Không xác định")).toBe("Không xác định");
    expect(lookupOwn(LABELS, "", "Không xác định")).toBe("Không xác định");
  });

  it.each(["constructor", "__proto__", "toString", "hasOwnProperty", "valueOf"])(
    "returns the fallback for the inherited name %s, not the value from the prototype",
    (key) => {
      expect(lookupOwn(LABELS, key, "Không xác định")).toBe("Không xác định");
    },
  );

  it("returns the fallback for a key that is not a string", () => {
    expect(lookupOwn(LABELS, null, "Không xác định")).toBe("Không xác định");
    expect(lookupOwn(LABELS, undefined, "Không xác định")).toBe("Không xác định");
    expect(lookupOwn(LABELS, 1, "Không xác định")).toBe("Không xác định");
  });

  it("returns the fallback that is given, including undefined", () => {
    expect(lookupOwn(LABELS, "Missing", undefined)).toBeUndefined();
    expect(lookupOwn(LABELS, "Missing", null)).toBeNull();
    expect(lookupOwn(LABELS, "Missing", "Missing")).toBe("Missing");
  });

  it("returns an own value even when it is falsy", () => {
    const counts: Record<string, number> = { zero: 0 };
    expect(lookupOwn(counts, "zero", 99)).toBe(0);
  });
});
