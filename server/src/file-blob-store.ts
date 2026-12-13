/** Local directory of ink/<sha256> files. Staging and tests only. */
import { mkdir, readFile, stat, writeFile } from "node:fs/promises";
import path from "node:path";
import { inkKey, MissingBlobError, SHA256, type BlobStore, type PutResult } from "./blob-store.js";

export class FileBlobStore implements BlobStore {
  constructor(private readonly root: string) {}

  private file(hash: string): string {
    if (!SHA256.test(hash)) throw new Error("bad hash");
    return path.join(this.root, inkKey(hash));
  }

  async has(hash: string): Promise<boolean> {
    try {
      await stat(this.file(hash));
      return true;
    } catch (err) {
      if ((err as NodeJS.ErrnoException).code === "ENOENT") return false;
      throw err;
    }
  }

  async put(hash: string, bytes: Uint8Array): Promise<PutResult> {
    const file = this.file(hash);
    if (await this.has(hash)) return "exists";
    await mkdir(path.dirname(file), { recursive: true });
    await writeFile(file, bytes);
    return "created";
  }

  async get(hash: string): Promise<Uint8Array> {
    try {
      return new Uint8Array(await readFile(this.file(hash)));
    } catch (err) {
      if ((err as NodeJS.ErrnoException).code === "ENOENT") throw new MissingBlobError(hash);
      throw err;
    }
  }

  async size(hash: string): Promise<number> {
    try {
      return (await stat(this.file(hash))).size;
    } catch (err) {
      if ((err as NodeJS.ErrnoException).code === "ENOENT") throw new MissingBlobError(hash);
      throw err;
    }
  }
}
