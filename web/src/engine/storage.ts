/**
 * java.io.File for the engine, on the origin-private file system. Sync access
 * handles can only be opened asynchronously, so every file lives in a
 * pre-opened slot and a pool of empty slots is topped up between engine calls.
 * Paths map to slots in an index written alternately to two files; a rename is
 * one durable index write.
 */

interface SyncHandle {
  read(buffer: Uint8Array, options: { at: number }): number;
  write(buffer: Uint8Array, options: { at: number }): number;
  truncate(size: number): void;
  getSize(): number;
  flush(): void;
  close(): void;
}

type FileHandle = FileSystemFileHandle & { createSyncAccessHandle(): Promise<SyncHandle> };

interface Index {
  seq: number;
  next: number;
  dirs: string[];
  files: Record<string, number>;
}

/**
 * Files one engine call may create. The largest is a sync: one pull page of
 * SyncEngine.PULL_LIMIT (12) logs, each at most a new log and a shelved copy.
 */
const SPARE = 48;
const encoder = new TextEncoder();
const decoder = new TextDecoder();

export class Storage {
  private readonly slots = new Map<number, SyncHandle>();
  private readonly spare: number[] = [];
  private index: Index = { seq: 0, next: 0, dirs: ["/"], files: {} };
  private indexFiles: SyncHandle[] = [];

  private constructor(private readonly dir: FileSystemDirectoryHandle) {}

  static async open(): Promise<Storage> {
    const root = await navigator.storage.getDirectory();
    const storage = new Storage(await root.getDirectoryHandle("zd-engine", { create: true }));
    await storage.load();
    return storage;
  }

  private async handle(name: string): Promise<SyncHandle> {
    const file = (await this.dir.getFileHandle(name, { create: true })) as FileHandle;
    for (let attempt = 0; ; attempt++) {
      try {
        return await file.createSyncAccessHandle();
      } catch (err) {
        // Another tab's engine is still closing its handles after "Switch editing here".
        if (attempt >= 50) throw err;
        await new Promise((resolve) => setTimeout(resolve, 100));
      }
    }
  }

  private async load(): Promise<void> {
    this.indexFiles = [await this.handle("index-a"), await this.handle("index-b")];
    const copies = this.indexFiles.map((h) => {
      try {
        const bytes = new Uint8Array(h.getSize());
        h.read(bytes, { at: 0 });
        return JSON.parse(decoder.decode(bytes)) as Index;
      } catch {
        return null;
      }
    });
    const best = copies.filter((c): c is Index => c !== null).sort((a, b) => b.seq - a.seq)[0];
    if (best) this.index = best;
    const used = new Set(Object.values(this.index.files));
    for (const slot of used) this.slots.set(slot, await this.handle(`s${slot}`));
    for (let slot = 0; slot < this.index.next; slot++) {
      if (!used.has(slot)) this.spare.push(slot);
    }
    await this.topUp();
  }

  /** Open empty slots so the next engine call can create files without waiting. */
  async topUp(): Promise<void> {
    while (this.spare.length < SPARE) this.spare.push(this.index.next++);
    for (const slot of this.spare) {
      if (!this.slots.has(slot)) this.slots.set(slot, await this.handle(`s${slot}`));
    }
  }

  close(): void {
    for (const h of [...this.slots.values(), ...this.indexFiles]) h.close();
    this.slots.clear();
  }

  private save(): boolean {
    this.index.seq++;
    const target = this.indexFiles[this.index.seq % 2];
    const bytes = encoder.encode(JSON.stringify(this.index));
    try {
      target.truncate(0);
      target.write(bytes, { at: 0 });
      target.flush();
      return true;
    } catch {
      return false;
    }
  }

  private file(path: string): SyncHandle | undefined {
    const slot = this.index.files[path];
    return slot === undefined ? undefined : this.slots.get(slot);
  }

  private parent(path: string): string {
    const cut = path.lastIndexOf("/");
    return cut <= 0 ? "/" : path.slice(0, cut);
  }

  private release(slot: number): void {
    this.slots.get(slot)?.truncate(0);
    this.spare.push(slot);
  }

  /** Forget every file but {@code keep}. */
  reset(keep: string): boolean {
    const dropped = Object.entries(this.index.files).filter(([path]) => path !== keep);
    for (const [path] of dropped) delete this.index.files[path];
    this.index.dirs = ["/"];
    if (!this.save()) return false;
    for (const [, slot] of dropped) this.release(slot);
    return true;
  }

  stat(path: string): number {
    if (this.index.dirs.includes(path)) return -2;
    const file = this.file(path);
    return file ? file.getSize() : -1;
  }

  list(path: string): string {
    const prefix = path === "/" ? "/" : `${path}/`;
    const names = [...Object.keys(this.index.files), ...this.index.dirs]
      .filter((p) => p.startsWith(prefix) && p !== prefix && !p.slice(prefix.length).includes("/"))
      .map((p) => p.slice(prefix.length));
    return names.join("\n");
  }

  mkdir(path: string): boolean {
    if (this.stat(path) !== -1 || !this.index.dirs.includes(this.parent(path))) return false;
    this.index.dirs.push(path);
    return this.save();
  }

  create(path: string): boolean {
    if (this.index.files[path] !== undefined) return true;
    if (!this.index.dirs.includes(this.parent(path))) return false;
    const slot = this.spare.shift();
    if (slot === undefined) return false;
    this.slots.get(slot)?.truncate(0);
    this.index.files[path] = slot;
    return this.save();
  }

  remove(path: string): boolean {
    const slot = this.index.files[path];
    if (slot === undefined) {
      const at = this.index.dirs.indexOf(path);
      if (at < 0 || this.list(path) !== "") return false;
      this.index.dirs.splice(at, 1);
      return this.save();
    }
    delete this.index.files[path];
    if (!this.save()) return false;
    this.release(slot);
    return true;
  }

  rename(from: string, to: string): boolean {
    const slot = this.index.files[from];
    if (slot === undefined || !this.index.dirs.includes(this.parent(to))) return false;
    const replaced = this.index.files[to];
    delete this.index.files[from];
    this.index.files[to] = slot;
    if (!this.save()) return false;
    if (replaced !== undefined) this.release(replaced);
    return true;
  }

  read(path: string, at: number, length: number): Int8Array {
    const file = this.file(path);
    if (!file) return new Int8Array(0);
    const bytes = new Uint8Array(Math.max(0, Math.min(length, file.getSize() - at)));
    const n = bytes.length ? file.read(bytes, { at }) : 0;
    return new Int8Array(bytes.buffer, 0, n);
  }

  write(path: string, at: number, bytes: Int8Array): boolean {
    const file = this.file(path);
    if (!file) return false;
    const view = new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    return file.write(view, { at }) === view.length;
  }

  resize(path: string, size: number): void {
    this.file(path)?.truncate(size);
  }

  flush(path: string): boolean {
    try {
      this.file(path)?.flush();
      return true;
    } catch {
      return false;
    }
  }
}
