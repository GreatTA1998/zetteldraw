/**
 * Base-62 fractional position keys ("a0", "a0V", "a1", ...), byte-for-byte compatible
 * with app/Positions.java and the `fractional-indexing` package (COLLATE "C").
 */

import { BadRequest } from "./types.js";

const DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
const ZERO = DIGITS[0];
const LAST = DIGITS[DIGITS.length - 1];
const SMALLEST_INTEGER = "A" + ZERO.repeat(26);

function integerLength(head: string): number {
  const code = head.charCodeAt(0);
  if (code >= 97 && code <= 122) return code - 97 + 2; // 'a'..'z'
  if (code >= 65 && code <= 90) return 90 - code + 2; // 'A'..'Z'
  throw new Error("invalid order key head: " + head);
}

function integerPart(key: string): string {
  const len = integerLength(key[0]);
  if (len > key.length) throw new Error("invalid order key: " + key);
  return key.slice(0, len);
}

function validateOrderKey(key: string): void {
  if (!key || key === SMALLEST_INTEGER) throw new Error("invalid order key: " + key);
  const i = integerPart(key);
  const f = key.slice(i.length);
  if (f.endsWith(ZERO)) throw new Error("invalid order key: " + key);
  for (let k = 1; k < key.length; k++) {
    if (DIGITS.indexOf(key[k]) < 0) throw new Error("invalid order key: " + key);
  }
}

function midpoint(a: string, b: string | null): string {
  if (b != null && a >= b) throw new Error(`${a} >= ${b}`);
  if (a.endsWith(ZERO) || (b && b.endsWith(ZERO))) throw new Error("trailing zero");
  if (b) {
    let n = 0;
    while (n < b.length && (a[n] ?? ZERO) === b[n]) n++;
    if (n > 0) return b.slice(0, n) + midpoint(a.slice(n), b.slice(n));
  }
  const digitA = a ? DIGITS.indexOf(a[0]) : 0;
  const digitB = b != null ? DIGITS.indexOf(b[0]) : DIGITS.length;
  if (digitB - digitA > 1) return DIGITS[Math.round(0.5 * (digitA + digitB))];
  if (b && b.length > 1) return b[0];
  return DIGITS[digitA] + midpoint(a.slice(1), null);
}

function incrementInteger(x: string): string | null {
  const head = x[0];
  const digs = x.slice(1).split("");
  let carry = true;
  for (let i = digs.length - 1; carry && i >= 0; i--) {
    const d = DIGITS.indexOf(digs[i]) + 1;
    if (d === DIGITS.length) digs[i] = ZERO;
    else {
      digs[i] = DIGITS[d];
      carry = false;
    }
  }
  if (!carry) return head + digs.join("");
  if (head === "Z") return "a" + ZERO;
  if (head === "z") return null;
  const h = String.fromCharCode(head.charCodeAt(0) + 1);
  const rest = digs.join("");
  return h + (h > "a" ? rest + ZERO : rest.slice(0, -1));
}

function decrementInteger(x: string): string | null {
  const head = x[0];
  const digs = x.slice(1).split("");
  let borrow = true;
  for (let i = digs.length - 1; borrow && i >= 0; i--) {
    const d = DIGITS.indexOf(digs[i]) - 1;
    if (d === -1) digs[i] = LAST;
    else {
      digs[i] = DIGITS[d];
      borrow = false;
    }
  }
  if (!borrow) return head + digs.join("");
  if (head === "a") return "Z" + LAST;
  if (head === "A") return null;
  const h = String.fromCharCode(head.charCodeAt(0) - 1);
  const rest = digs.join("");
  return h + (h < "Z" ? rest + LAST : rest.slice(0, -1));
}

/**
 * A write may store `position` only when it is an order key, or when it leaves
 * an already stored invalid key unchanged. The live stress rows stay put.
 */
export function assertWritablePosition(position: string, stored?: string | null): void {
  if (isOrderKey(position) || (stored != null && position === stored)) return;
  throw new BadRequest(`invalid order key: ${position}`);
}

/** True when `key` is a base-62 fractional position. Stored junk such as `zzzz-stress-b` is false. */
export function isOrderKey(key: string | null | undefined): key is string {
  if (key == null) return false;
  try {
    validateOrderKey(key);
    return true;
  } catch {
    return false;
  }
}

/** Last valid position in `positions`, or null when none of them is an order key. */
export function lastOrderKey(positions: Iterable<string | null | undefined>): string | null {
  let last: string | null = null;
  for (const position of positions) {
    if (!isOrderKey(position)) continue;
    if (last == null || position > last) last = position;
  }
  return last;
}

/** Nearest valid order key at `from`, walking by `dir`. Invalid siblings are skipped. */
export function orderNeighbor(positions: readonly (string | null | undefined)[], from: number, dir: -1 | 1): string | null {
  for (let i = from; i >= 0 && i < positions.length; i += dir) {
    const position = positions[i];
    if (isOrderKey(position)) return position;
  }
  return null;
}

/** Generate a base-62 key strictly between `a` and `b`; either end may be null. */
export function positionBetween(a: string | null, b: string | null): string {
  try {
    return positionBetweenOrThrow(a, b);
  } catch (err) {
    throw new BadRequest(err instanceof Error ? err.message : "invalid order key");
  }
}

function positionBetweenOrThrow(a: string | null, b: string | null): string {
  if (a != null) validateOrderKey(a);
  if (b != null) validateOrderKey(b);
  if (a != null && b != null && a >= b) throw new Error(`${a} >= ${b}`);
  if (a == null) {
    if (b == null) return "a" + ZERO;
    const ib = integerPart(b);
    const fb = b.slice(ib.length);
    if (ib === SMALLEST_INTEGER) return ib + midpoint("", fb);
    if (ib < b) return ib;
    const res = decrementInteger(ib);
    if (res == null) throw new Error("cannot decrement any more");
    return res;
  }
  if (b == null) {
    const ia = integerPart(a);
    const fa = a.slice(ia.length);
    const i = incrementInteger(ia);
    return i == null ? ia + midpoint(fa, null) : i;
  }
  const ia = integerPart(a);
  const fa = a.slice(ia.length);
  const ib = integerPart(b);
  const fb = b.slice(ib.length);
  if (ia === ib) return ia + midpoint(fa, fb);
  const i = incrementInteger(ia);
  if (i == null) throw new Error("cannot increment any more");
  if (i < b) return i;
  return ia + midpoint(fa, null);
}
