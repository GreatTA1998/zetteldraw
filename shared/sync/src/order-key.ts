import { BadRequest } from "./types.js";

const DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
const SMALLEST_INTEGER = "A" + DIGITS[0].repeat(26);

/** Boox's Positions keys: a head letter sizes the integer part, base-62 digits follow, no trailing zero. */
function isOrderKey(key: string): boolean {
  const code = key.charCodeAt(0);
  const len = code >= 97 && code <= 122 ? code - 95 : code >= 65 && code <= 90 ? 92 - code : 0;
  if (!len || len > key.length || key === SMALLEST_INTEGER) return false;
  if (key.length > len && key.endsWith(DIGITS[0])) return false;
  return [...key.slice(1)].every((digit) => DIGITS.includes(digit));
}

/** A new key must be an order key. An already stored invalid key may stay unchanged. */
export function assertWritablePosition(position: string, stored?: string | null): void {
  if (isOrderKey(position) || (stored != null && position === stored)) return;
  throw new BadRequest(`invalid order key: ${position}`);
}
