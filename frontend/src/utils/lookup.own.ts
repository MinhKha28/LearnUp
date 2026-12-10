/**
 * Reads `table[key]` only when `key` is a string and an own key of `table`; anything else gives `fallback`.
 * A plain `table[key]` follows the prototype chain, so a server value such as "constructor", "__proto__"
 * or "toString" would return an inherited function or object instead of falling back.
 */
export const lookupOwn = <T extends object, F>(
  table: T,
  key: unknown,
  fallback: F,
): T[keyof T] | F =>
  typeof key === "string" && Object.hasOwn(table, key)
    ? table[key as keyof T]
    : fallback;
