/** @deprecated Prefer ./blob-store — aliases keep existing imports compiling. */
export {
  R2BlobStore as R2InkStore,
  R2BlobStore,
  SHA256,
  MAX_BYTES,
  sha256Hex,
  inkKey,
  type BlobStore as InkStore,
  type PutResult,
} from "./blob-store";
