export {
  SUPPORTED_VERSIONS,
  WRITER_VERSION,
  LEGACY_PAGE_WIDTH,
  PAGE_WIDTH_PX,
  OP,
  TEAR,
  isSupportedVersion,
  assertSupportedVersion,
} from "./versions.js";

export {
  ZdlFormatError,
  replayZdl,
  readSliceIndex,
  strokesForSlice,
  indexOfSliceId,
  type PaperPoint,
  type PaperStroke,
  type ZdlSlice,
  type ZdlPaper,
} from "./codec.js";
