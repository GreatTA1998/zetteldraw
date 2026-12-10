/**
 * Named ZDL version contract. Numbers must match {@code ../versions.json}
 * (enforced by shared/zdl tests). Unknown version → loud error, never blank.
 */

/** On-disk versions this codec accepts. */
export const SUPPORTED_VERSIONS = Object.freeze([1, 2]);

/** Version byte the device writer currently emits. */
export const WRITER_VERSION = 2;

/** Go 7 portrait width — default pageWidth for v1 logs. */
export const LEGACY_PAGE_WIDTH = 1264;

/** @deprecated Prefer LEGACY_PAGE_WIDTH; kept for companion import sites. */
export const PAGE_WIDTH_PX = LEGACY_PAGE_WIDTH;

export const OP = Object.freeze({
  APPEND: 1,
  DELETE: 2,
  TRANSLATE: 3,
  TEAR: 4,
  EXTEND: 5,
});

export const TEAR = Object.freeze({
  DELETE: 1,
  WIPE: 2,
});

export function isSupportedVersion(version: number): boolean {
  return (SUPPORTED_VERSIONS as readonly number[]).includes(version);
}

export function assertSupportedVersion(version: number): void {
  if (!isSupportedVersion(version)) {
    throw new Error(`unsupported notebook log ${version}`);
  }
}
