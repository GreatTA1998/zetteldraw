/**
 * Companion ZDL reader — re-exports the canonical codec.
 * Do not redefine MAGIC / version / ops here; edit shared/zdl.
 */
export {
  ZdlFormatError,
  PAGE_WIDTH_PX,
  LEGACY_PAGE_WIDTH,
  WRITER_VERSION,
  SUPPORTED_VERSIONS,
  replayZdl,
  readSliceIndex,
  strokesForSlice,
  indexOfSliceId,
  type PaperPoint,
  type PaperStroke,
  type ZdlSlice,
  type ZdlPaper,
} from "@zetteldraw/zdl";
