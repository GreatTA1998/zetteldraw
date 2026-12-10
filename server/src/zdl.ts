/** Sync ZDL structure index — Buffer adapter over canonical codec. Edit shared/zdl. */
import { readSliceIndex as readShared, ZdlFormatError, type ZdlSlice } from "@zetteldraw/zdl";
export { ZdlFormatError, type ZdlSlice };
export function readSliceIndex(bytes: Buffer): ZdlSlice[] {
  return readShared(new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength));
}
