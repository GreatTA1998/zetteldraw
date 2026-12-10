/**
 * Sync-server ZDL structure index — Buffer adapter over the canonical codec.
 * Do not redefine MAGIC / version / ops here; edit shared/zdl.
 */
import {
  readSliceIndex as readSliceIndexShared,
  ZdlFormatError,
  type ZdlSlice,
} from "@zetteldraw/zdl";

export { ZdlFormatError, type ZdlSlice };

export function readSliceIndex(bytes: Buffer): ZdlSlice[] {
  return readSliceIndexShared(new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength));
}
