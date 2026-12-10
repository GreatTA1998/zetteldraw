/** Companion ZDL reader — re-exports canonical codec. Edit shared/zdl. */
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
