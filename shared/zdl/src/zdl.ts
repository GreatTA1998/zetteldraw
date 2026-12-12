/**
 * Canonical Ready .zdl codec (device NotebookPaper layout).
 * Web + sync import this — do not redefine MAGIC / version / ops elsewhere.
 * Numbers must match ../versions.json (enforced by fixtures test).
 */

const MAGIC0 = 0x5a; // Z
const MAGIC1 = 0x44; // D
const MAGIC2 = 0x4c; // L
/** On-disk versions this codec accepts. Unknown → loud error. */
export const SUPPORTED_VERSIONS = Object.freeze([1, 2]);
/** Version byte the device writer currently emits. */
export const WRITER_VERSION = 2;
/** Go 7 portrait width — default pageWidth for v1 logs. */
export const PAGE_WIDTH_PX = 1264;
export const LEGACY_PAGE_WIDTH = PAGE_WIDTH_PX;
const OP_APPEND = 1;
const OP_DELETE = 2;
const OP_TRANSLATE = 3;
const OP_TEAR = 4;
const OP_EXTEND = 5;
const TEAR_DELETE = 1;
const TEAR_WIPE = 2;
const STROKE_POINT_BYTES = 28;
const BASE_WIDTH_PX = 5.91;

export class ZdlFormatError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "ZdlFormatError";
  }
}

export function assertSupportedVersion(version: number): void {
  if (!(SUPPORTED_VERSIONS as readonly number[]).includes(version)) {
    throw new ZdlFormatError(`unsupported notebook log ${version}`);
  }
}

export interface PaperPoint {
  x: number;
  y: number;
  pressure: number;
  size: number;
  tiltX: number;
  tiltY: number;
  t: number;
}

export interface PaperStroke {
  id: string;
  points: PaperPoint[];
  widths: number[];
  color: number;
  bounds: { left: number; top: number; right: number; bottom: number };
  maxWidth: number;
}

export interface ZdlSlice {
  id: string;
  height: number;
}

export interface ZdlPaper {
  pageWidth: number;
  sliceHeight: number;
  slices: ZdlSlice[];
  strokes: PaperStroke[];
}

function boundsOf(points: PaperPoint[], pad: number) {
  if (points.length === 0) {
    return { left: 0, top: 0, right: 0, bottom: 0 };
  }
  let left = points[0].x;
  let top = points[0].y;
  let right = points[0].x;
  let bottom = points[0].y;
  for (let i = 1; i < points.length; i++) {
    const p = points[i];
    if (p.x < left) left = p.x;
    if (p.y < top) top = p.y;
    if (p.x > right) right = p.x;
    if (p.y > bottom) bottom = p.y;
  }
  return { left: left - pad, top: top - pad, right: right + pad, bottom: bottom + pad };
}

function makeStroke(id: string, points: PaperPoint[], widths: number[], color = 0xff000000): PaperStroke {
  let max = BASE_WIDTH_PX;
  for (const w of widths) {
    if (w > max) max = w;
  }
  return { id, points, widths, color, maxWidth: max, bounds: boundsOf(points, max * 0.5 + 2) };
}

function translateStroke(stroke: PaperStroke, dx: number, dy: number): PaperStroke {
  if (dx === 0 && dy === 0) return stroke;
  const points = stroke.points.map((p) => ({ ...p, x: p.x + dx, y: p.y + dy }));
  return makeStroke(stroke.id, points, stroke.widths.slice(), stroke.color);
}

function readId(view: DataView, offset: number): { id: string; next: number } {
  if (offset + 2 > view.byteLength) throw new ZdlFormatError("truncated id");
  const n = view.getUint16(offset);
  const start = offset + 2;
  if (n > view.byteLength - start) throw new ZdlFormatError("truncated id body");
  const bytes = new Uint8Array(view.buffer, view.byteOffset + start, n);
  return { id: new TextDecoder().decode(bytes), next: start + n };
}

function readIds(view: DataView, offset: number): { ids: string[]; next: number } {
  if (offset + 4 > view.byteLength) throw new ZdlFormatError("truncated id list");
  const n = view.getInt32(offset);
  if (n < 0 || n > 100_000) throw new ZdlFormatError(`bad id count ${n}`);
  let o = offset + 4;
  const ids: string[] = [];
  for (let i = 0; i < n; i++) {
    const id = readId(view, o);
    ids.push(id.id);
    o = id.next;
  }
  return { ids, next: o };
}

function readStroke(view: DataView, offset: number): { stroke: PaperStroke; next: number } {
  const id = readId(view, offset);
  let o = id.next;
  if (o + 12 > view.byteLength) throw new ZdlFormatError("truncated stroke");
  const n = view.getInt32(o);
  o += 4;
  if (n < 0 || n > (view.byteLength - (o + 8)) / STROKE_POINT_BYTES) {
    throw new ZdlFormatError(`bad stroke point count ${n}`);
  }
  const t0 = Number(view.getBigInt64(o));
  o += 8;
  const points: PaperPoint[] = new Array(n);
  const widths = new Array<number>(n);
  for (let i = 0; i < n; i++) {
    points[i] = {
      x: view.getFloat32(o),
      y: view.getFloat32(o + 4),
      pressure: view.getFloat32(o + 8),
      size: view.getFloat32(o + 12),
      tiltX: view.getInt16(o + 16),
      tiltY: view.getInt16(o + 18),
      t: t0 + view.getInt32(o + 20),
    };
    widths[i] = view.getFloat32(o + 24);
    o += STROKE_POINT_BYTES;
  }
  let color = 0xff000000;
  if (o + 4 <= view.byteLength) {
    color = view.getInt32(o);
    o += 4; // legacy ARGB trailer
  }
  return { stroke: makeStroke(id.id, points, widths, color), next: o };
}

interface Piece {
  points: PaperPoint[];
  widths: number[];
  inside: boolean;
}

function sideOf(y: number, top: number, bottom: number): number {
  if (y < top) return -1;
  if (y >= bottom) return 1;
  return 0;
}

function edgesBetween(from: number, to: number, top: number, bottom: number): number[] {
  if (from === to) return [];
  if (from < 0 && to > 0) return [top, bottom];
  if (from > 0 && to < 0) return [bottom, top];
  if ((from < 0 && to === 0) || (from === 0 && to < 0)) return [top];
  return [bottom];
}

function lerp(
  a: PaperPoint,
  b: PaperPoint,
  wa: number,
  wb: number,
  t: number,
): { point: PaperPoint; width: number } {
  const f = Math.fround(t < 0 ? 0 : t > 1 ? 1 : t);
  const mix = (x: number, y: number) => Math.fround(x + Math.fround(Math.fround(y - x) * f));
  return {
    point: {
      x: mix(a.x, b.x),
      y: mix(a.y, b.y),
      pressure: mix(a.pressure, b.pressure),
      size: mix(a.size, b.size),
      tiltX: Math.round(mix(a.tiltX, b.tiltX)),
      tiltY: Math.round(mix(a.tiltY, b.tiltY)),
      t: a.t + Math.trunc(Math.fround(Math.fround(b.t - a.t) * f)),
    },
    width: mix(wa, wb),
  };
}

function split(stroke: PaperStroke, top: number, bottom: number): Piece[] {
  const points = stroke.points;
  const widths = stroke.widths;
  const pieces: Piece[] = [];
  let cur: PaperPoint[] = [{ ...points[0] }];
  let curW: number[] = [widths[0]];
  let side = sideOf(points[0].y, top, bottom);
  for (let i = 1; i < points.length; i++) {
    const point = points[i];
    const next = sideOf(point.y, top, bottom);
    if (next === side) {
      cur.push({ ...point });
      curW.push(widths[i]);
      continue;
    }
    const edges = edgesBetween(side, next, top, bottom);
    const prev = points[i - 1];
    const prevW = widths[i - 1];
    let walk = side;
    for (const edge of edges) {
      const span = Math.fround(point.y - prev.y);
      const t = span === 0 ? 0 : Math.fround(Math.fround(edge - prev.y) / span);
      const at = lerp(prev, point, prevW, widths[i], t);
      cur.push(at.point);
      curW.push(at.width);
      pieces.push({ points: cur, widths: curW, inside: walk === 0 });
      cur = [{ ...at.point }];
      curW = [at.width];
      walk = walk + (next > side ? 1 : -1);
    }
    cur.push({ ...point });
    curW.push(widths[i]);
    side = next;
  }
  if (cur.length > 0) {
    pieces.push({ points: cur, widths: curW, inside: side === 0 });
  }
  return pieces;
}

function whollyInside(stroke: PaperStroke, top: number, bottom: number): boolean {
  for (const p of stroke.points) {
    if (p.y < top || p.y >= bottom) return false;
  }
  return true;
}

function originOf(heights: number[], index: number): number {
  let y = 0;
  const n = Math.min(Math.max(index, 0), heights.length);
  for (let i = 0; i < n; i++) y += heights[i];
  return y;
}

/** Full Ready replay — strokes + structure. */
export function replayZdl(bytes: ArrayBuffer | Uint8Array): ZdlPaper {
  const view =
    bytes instanceof Uint8Array
      ? new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
      : new DataView(bytes);
  if (
    view.byteLength < 12 ||
    view.getUint8(0) !== MAGIC0 ||
    view.getUint8(1) !== MAGIC1 ||
    view.getUint8(2) !== MAGIC2
  ) {
    throw new ZdlFormatError("not a notebook ink log");
  }
  const version = view.getUint8(3);
  if (!(SUPPORTED_VERSIONS as readonly number[]).includes(version)) {
    throw new ZdlFormatError(`unsupported notebook log ${version}`);
  }
  let o = 4;
  let pageWidth = PAGE_WIDTH_PX;
  if (version === WRITER_VERSION) {
    pageWidth = view.getInt32(o);
    o += 4;
    if (pageWidth <= 0) throw new ZdlFormatError(`bad page width ${pageWidth}`);
  }
  const sliceHeight = view.getInt32(o);
  o += 4;
  const sliceCount = view.getInt32(o);
  o += 4;
  if (sliceCount < 0 || sliceCount > 100_000) {
    throw new ZdlFormatError(`bad slice count ${sliceCount}`);
  }
  const heights: number[] = [];
  const sliceIds: string[] = [];
  for (let i = 0; i < sliceCount; i++) {
    if (o + 4 > view.byteLength) throw new ZdlFormatError("truncated slice height");
    const height = view.getInt32(o);
    o += 4;
    if (height <= 0) throw new ZdlFormatError("bad slice height");
    const id = readId(view, o);
    o = id.next;
    heights.push(height);
    sliceIds.push(id.id);
  }

  let strokes: PaperStroke[] = [];

  const shiftStrokesFrom = (y: number, dy: number) => {
    for (let i = 0; i < strokes.length; i++) {
      const stroke = strokes[i];
      for (const p of stroke.points) {
        if (p.y >= y) {
          strokes[i] = translateStroke(stroke, 0, dy);
          break;
        }
      }
    }
  };

  const closeGap = (slice: number) => {
    const height = heights[slice];
    shiftStrokesFrom(originOf(heights, slice) + height - 0.01, -height);
    heights.splice(slice, 1);
    sliceIds.splice(slice, 1);
  };

  const cut = (slice: number, recordedNewIds: string[]) => {
    const top = originOf(heights, slice);
    const bottom = top + heights[slice];
    let cursor = 0;
    const next: PaperStroke[] = [];
    for (const stroke of strokes) {
      if (stroke.bounds.bottom < top || stroke.bounds.top >= bottom) {
        next.push(stroke);
        continue;
      }
      if (whollyInside(stroke, top, bottom)) {
        continue;
      }
      const pieces = split(stroke, top, bottom);
      let keptId = false;
      for (const piece of pieces) {
        let id: string;
        if (!piece.inside && !keptId) {
          id = stroke.id;
          keptId = true;
        } else {
          id = cursor < recordedNewIds.length ? recordedNewIds[cursor++] : stroke.id;
        }
        if (!piece.inside) {
          next.push(makeStroke(id, piece.points, piece.widths, stroke.color));
        }
      }
    }
    strokes = next;
  };

  const applyTear = (slice: number, kind: number, newIds: string[]) => {
    cut(slice, newIds);
    if (kind !== TEAR_WIPE) closeGap(slice);
  };

  while (o + 5 <= view.byteLength) {
    const op = view.getUint8(o);
    o += 1;
    const len = view.getInt32(o);
    o += 4;
    if (len < 0 || o + len > view.byteLength) break;
    const start = o;
    const end = o + len;
    o = end;
    try {
      const payload = new DataView(view.buffer, view.byteOffset + start, len);
      let p = 0;
      if (op === OP_APPEND) {
        const { stroke } = readStroke(payload, 0);
        strokes.push(stroke);
      } else if (op === OP_DELETE) {
        const { ids } = readIds(payload, 0);
        const gone = new Set(ids);
        strokes = strokes.filter((s) => !gone.has(s.id));
      } else if (op === OP_TRANSLATE) {
        const ids = readIds(payload, 0);
        p = ids.next;
        const dx = payload.getFloat32(p);
        const dy = payload.getFloat32(p + 4);
        const want = new Set(ids.ids);
        strokes = strokes.map((s) => (want.has(s.id) ? translateStroke(s, dx, dy) : s));
      } else if (op === OP_TEAR) {
        if (len < 5) throw new ZdlFormatError("truncated tear");
        const kind = payload.getUint8(0);
        const slice = payload.getInt32(1);
        const newIds = readIds(payload, 5).ids;
        if (slice >= 0 && slice < heights.length) {
          applyTear(slice, kind, newIds);
        }
      } else if (op === OP_EXTEND) {
        const id = readId(payload, 0);
        p = id.next;
        if (p + 4 > len) throw new ZdlFormatError("truncated extend");
        const height = payload.getInt32(p);
        if (height <= 0) throw new ZdlFormatError("bad extend height");
        heights.push(height);
        sliceIds.push(id.id);
      } else {
        throw new ZdlFormatError(`bad log op ${op}`);
      }
    } catch {
      // Heal-in-place: keep good prefix (same as NotebookPaper.replay).
      break;
    }
  }

  return {
    pageWidth,
    sliceHeight,
    slices: sliceIds.map((id, i) => ({ id, height: heights[i] })),
    strokes,
  };
}

/** Strokes whose bounds meet this slice, shifted into page-local coordinates. */
export function strokesForSlice(paper: ZdlPaper, sliceIndex: number): PaperStroke[] {
  if (sliceIndex < 0 || sliceIndex >= paper.slices.length) return [];
  const top = originOf(
    paper.slices.map((s) => s.height),
    sliceIndex,
  );
  const bottom = top + paper.slices[sliceIndex].height;
  const hit: PaperStroke[] = [];
  for (const stroke of paper.strokes) {
    if (stroke.bounds.bottom >= top && stroke.bounds.top < bottom) {
      hit.push(translateStroke(stroke, 0, -top));
    }
  }
  return hit;
}

export function indexOfSliceId(paper: ZdlPaper, id: string): number {
  return paper.slices.findIndex((s) => s.id === id);
}

/**
 * Live page order: header slices + EXTEND − TEAR deletes (wipe keeps empty).
 * Stroke ops skipped by length.
 */
export function readSliceIndex(bytes: ArrayBuffer | Uint8Array): ZdlSlice[] {
  const view =
    bytes instanceof Uint8Array
      ? new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
      : new DataView(bytes);
  if (
    view.byteLength < 12 ||
    view.getUint8(0) !== MAGIC0 ||
    view.getUint8(1) !== MAGIC1 ||
    view.getUint8(2) !== MAGIC2
  ) {
    throw new ZdlFormatError("not a notebook ink log");
  }
  const version = view.getUint8(3);
  assertSupportedVersion(version);
  let o = 4;
  if (version === WRITER_VERSION) o += 4; // pageWidth
  o += 4; // sliceHeight
  const sliceCount = view.getInt32(o);
  o += 4;
  if (sliceCount < 0 || sliceCount > 100_000) {
    throw new ZdlFormatError(`bad slice count ${sliceCount}`);
  }
  const slices: ZdlSlice[] = [];
  for (let i = 0; i < sliceCount; i++) {
    if (o + 4 > view.byteLength) throw new ZdlFormatError("truncated slice height");
    const height = view.getInt32(o);
    o += 4;
    if (height <= 0) throw new ZdlFormatError("bad slice height");
    const id = readId(view, o);
    o = id.next;
    slices.push({ id: id.id, height });
  }
  while (o + 5 <= view.byteLength) {
    const op = view.getUint8(o);
    o += 1;
    const len = view.getInt32(o);
    o += 4;
    if (len < 0 || o + len > view.byteLength) break;
    const payload = new DataView(view.buffer, view.byteOffset + o, len);
    o += len;
    if (op === OP_APPEND || op === OP_DELETE || op === OP_TRANSLATE) continue;
    if (op === OP_EXTEND) {
      const id = readId(payload, 0);
      let p = id.next;
      if (p + 4 > len) throw new ZdlFormatError("truncated extend");
      const height = payload.getInt32(p);
      if (height <= 0) throw new ZdlFormatError("bad extend height");
      slices.push({ id: id.id, height });
      continue;
    }
    if (op === OP_TEAR) {
      if (len < 5) throw new ZdlFormatError("truncated tear");
      const kind = payload.getUint8(0);
      const slice = payload.getInt32(1);
      if (slice < 0 || slice >= slices.length) continue;
      if (kind !== TEAR_WIPE) slices.splice(slice, 1);
      continue;
    }
    throw new ZdlFormatError(`bad log op ${op}`);
  }
  return slices;
}

function utf8(id: string): Uint8Array {
  return new TextEncoder().encode(id);
}

function putId(out: number[], id: string) {
  const bytes = utf8(id);
  out.push((bytes.length >> 8) & 0xff, bytes.length & 0xff);
  for (const b of bytes) out.push(b);
}

function putI32(out: number[], n: number) {
  out.push((n >> 24) & 0xff, (n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff);
}

function putF32(view: DataView, offset: number, n: number) {
  view.setFloat32(offset, n);
}

/** Compact v2 Ready log: header slices + one APPEND per stroke. */
export function encodeCompact(paper: ZdlPaper): Uint8Array {
  const head: number[] = [MAGIC0, MAGIC1, MAGIC2, WRITER_VERSION];
  putI32(head, paper.pageWidth);
  putI32(head, paper.sliceHeight);
  putI32(head, paper.slices.length);
  for (const slice of paper.slices) {
    putI32(head, slice.height);
    putId(head, slice.id);
  }
  const chunks: Uint8Array[] = [Uint8Array.from(head)];
  for (const stroke of paper.strokes) {
    if (stroke.points.length === 0) continue;
    const idBytes = utf8(stroke.id);
    const payloadLen = 2 + idBytes.length + 4 + 8 + stroke.points.length * STROKE_POINT_BYTES + 4;
    const rec = new Uint8Array(5 + payloadLen);
    const view = new DataView(rec.buffer);
    rec[0] = OP_APPEND;
    view.setInt32(1, payloadLen);
    let o = 5;
    view.setUint16(o, idBytes.length);
    rec.set(idBytes, o + 2);
    o += 2 + idBytes.length;
    view.setInt32(o, stroke.points.length);
    o += 4;
    const t0 = stroke.points[0].t;
    view.setBigInt64(o, BigInt(Math.trunc(t0)));
    o += 8;
    for (let i = 0; i < stroke.points.length; i++) {
      const p = stroke.points[i];
      putF32(view, o, p.x);
      putF32(view, o + 4, p.y);
      putF32(view, o + 8, p.pressure);
      putF32(view, o + 12, p.size);
      view.setInt16(o + 16, p.tiltX);
      view.setInt16(o + 18, p.tiltY);
      view.setInt32(o + 20, Math.trunc(p.t - t0));
      putF32(view, o + 24, stroke.widths[i] ?? BASE_WIDTH_PX);
      o += STROKE_POINT_BYTES;
    }
    view.setInt32(o, 0xff000000);
    chunks.push(rec);
  }
  const total = chunks.reduce((n, c) => n + c.length, 0);
  const out = new Uint8Array(total);
  let at = 0;
  for (const c of chunks) {
    out.set(c, at);
    at += c.length;
  }
  return out;
}

function writeIdBytes(id: string): Uint8Array {
  const body = new TextEncoder().encode(id);
  const out = new Uint8Array(2 + body.byteLength);
  new DataView(out.buffer).setUint16(0, body.byteLength);
  out.set(body, 2);
  return out;
}

/**
 * Live strokes stay as views into the source log until a tear or a shift
 * has to rewrite them. The app already holds the paper; the cloud does not,
 * and a full point graph of a large Ready log does not fit the free instance.
 */
interface LiveStroke {
  id: string;
  color: number;
  dx: number;
  dy: number;
  view?: DataView;
  pointAt?: number;
  n: number;
  t0: number;
  points?: PaperPoint[];
  widths?: number[];
}

interface LivePaper {
  pageWidth: number;
  sliceHeight: number;
  heights: number[];
  ids: string[];
  strokes: LiveStroke[];
}

function asBytes(bytes: ArrayBuffer | Uint8Array): Uint8Array {
  return bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
}

function livePoint(stroke: LiveStroke, i: number): PaperPoint {
  if (stroke.points) {
    const p = stroke.points[i];
    return { ...p, x: p.x + stroke.dx, y: p.y + stroke.dy };
  }
  const view = stroke.view!;
  const o = stroke.pointAt! + i * STROKE_POINT_BYTES;
  return {
    x: view.getFloat32(o) + stroke.dx,
    y: view.getFloat32(o + 4) + stroke.dy,
    pressure: view.getFloat32(o + 8),
    size: view.getFloat32(o + 12),
    tiltX: view.getInt16(o + 16),
    tiltY: view.getInt16(o + 18),
    t: stroke.t0 + view.getInt32(o + 20),
  };
}

function liveWidth(stroke: LiveStroke, i: number): number {
  if (stroke.widths) return stroke.widths[i] ?? BASE_WIDTH_PX;
  return stroke.view!.getFloat32(stroke.pointAt! + i * STROKE_POINT_BYTES + 24);
}

function liveBounds(stroke: LiveStroke): { top: number; bottom: number } {
  let top = Infinity;
  let bottom = -Infinity;
  let max = BASE_WIDTH_PX;
  for (let i = 0; i < stroke.n; i++) {
    const y = stroke.points ? stroke.points[i].y + stroke.dy : stroke.view!.getFloat32(stroke.pointAt! + i * STROKE_POINT_BYTES + 4) + stroke.dy;
    const w = liveWidth(stroke, i);
    if (w > max) max = w;
    if (y < top) top = y;
    if (y > bottom) bottom = y;
  }
  if (stroke.n === 0) return { top: 0, bottom: 0 };
  const pad = max * 0.5 + 2;
  return { top: top - pad, bottom: bottom + pad };
}

function decodeLive(stroke: LiveStroke): PaperStroke {
  const points: PaperPoint[] = new Array(stroke.n);
  const widths: number[] = new Array(stroke.n);
  for (let i = 0; i < stroke.n; i++) {
    points[i] = livePoint(stroke, i);
    widths[i] = liveWidth(stroke, i);
  }
  return makeStroke(stroke.id, points, widths, stroke.color);
}

function ownedStroke(id: string, points: PaperPoint[], widths: number[], color: number): LiveStroke {
  return { id, color, dx: 0, dy: 0, n: points.length, t0: points[0]?.t ?? 0, points, widths };
}

function readLiveStroke(view: DataView, offset: number): { stroke: LiveStroke; next: number } {
  const id = readId(view, offset);
  let o = id.next;
  if (o + 12 > view.byteLength) throw new ZdlFormatError("truncated stroke");
  const n = view.getInt32(o);
  o += 4;
  if (n < 0 || n > (view.byteLength - (o + 8)) / STROKE_POINT_BYTES) {
    throw new ZdlFormatError(`bad stroke point count ${n}`);
  }
  const t0 = Number(view.getBigInt64(o));
  o += 8;
  const pointAt = o;
  o += n * STROKE_POINT_BYTES;
  let color = 0xff000000;
  if (o + 4 <= view.byteLength) {
    color = view.getInt32(o);
    o += 4;
  }
  return { stroke: { id: id.id, color, dx: 0, dy: 0, view, pointAt, n, t0 }, next: o };
}

function livePaper(bytes: ArrayBuffer | Uint8Array): LivePaper {
  const src = asBytes(bytes);
  const view = new DataView(src.buffer, src.byteOffset, src.byteLength);
  if (view.byteLength < 12 || view.getUint8(0) !== MAGIC0 || view.getUint8(1) !== MAGIC1 || view.getUint8(2) !== MAGIC2) {
    throw new ZdlFormatError("not a notebook ink log");
  }
  const version = view.getUint8(3);
  assertSupportedVersion(version);
  let o = 4;
  let pageWidth = PAGE_WIDTH_PX;
  if (version === WRITER_VERSION) {
    pageWidth = view.getInt32(o);
    o += 4;
    if (pageWidth <= 0) throw new ZdlFormatError(`bad page width ${pageWidth}`);
  }
  const sliceHeight = view.getInt32(o);
  o += 4;
  const sliceCount = view.getInt32(o);
  o += 4;
  if (sliceCount < 0 || sliceCount > 100_000) throw new ZdlFormatError(`bad slice count ${sliceCount}`);
  const heights: number[] = [];
  const ids: string[] = [];
  for (let i = 0; i < sliceCount; i++) {
    if (o + 4 > view.byteLength) throw new ZdlFormatError("truncated slice height");
    const height = view.getInt32(o);
    o += 4;
    if (height <= 0) throw new ZdlFormatError("bad slice height");
    const id = readId(view, o);
    o = id.next;
    heights.push(height);
    ids.push(id.id);
  }
  let strokes: LiveStroke[] = [];
  const shiftFrom = (y: number, dy: number) => {
    for (const stroke of strokes) {
      for (let i = 0; i < stroke.n; i++) {
        const py = stroke.points ? stroke.points[i].y + stroke.dy : viewY(stroke, i);
        if (py >= y) {
          stroke.dy += dy;
          break;
        }
      }
    }
  };
  const closeGap = (slice: number) => {
    const height = heights[slice];
    shiftFrom(originOf(heights, slice) + height - 0.01, -height);
    heights.splice(slice, 1);
    ids.splice(slice, 1);
  };
  const applyTear = (slice: number, kind: number, recorded: string[]) => {
    const cut = cutLive(strokes, heights, slice, recorded);
    strokes = cut.stayed;
    if (kind !== TEAR_WIPE) closeGap(slice);
  };
  while (o + 5 <= view.byteLength) {
    const op = view.getUint8(o);
    o += 1;
    const len = view.getInt32(o);
    o += 4;
    if (len < 0 || o + len > view.byteLength) break;
    const start = o;
    o += len;
    try {
      const payload = new DataView(view.buffer, view.byteOffset + start, len);
      if (op === OP_APPEND) {
        strokes.push(readLiveStroke(payload, 0).stroke);
      } else if (op === OP_DELETE) {
        const gone = new Set(readIds(payload, 0).ids);
        strokes = strokes.filter((s) => !gone.has(s.id));
      } else if (op === OP_TRANSLATE) {
        const list = readIds(payload, 0);
        const dx = payload.getFloat32(list.next);
        const dy = payload.getFloat32(list.next + 4);
        const want = new Set(list.ids);
        for (const stroke of strokes) {
          if (!want.has(stroke.id)) continue;
          stroke.dx += dx;
          stroke.dy += dy;
        }
      } else if (op === OP_TEAR) {
        if (len < 5) throw new ZdlFormatError("truncated tear");
        const kind = payload.getUint8(0);
        const slice = payload.getInt32(1);
        const newIds = readIds(payload, 5).ids;
        if (slice >= 0 && slice < heights.length) applyTear(slice, kind, newIds);
      } else if (op === OP_EXTEND) {
        const id = readId(payload, 0);
        if (id.next + 4 > len) throw new ZdlFormatError("truncated extend");
        const height = payload.getInt32(id.next);
        if (height <= 0) throw new ZdlFormatError("bad extend height");
        heights.push(height);
        ids.push(id.id);
      } else {
        throw new ZdlFormatError(`bad log op ${op}`);
      }
    } catch {
      break;
    }
  }
  return { pageWidth, sliceHeight, heights, ids, strokes };
}

function viewY(stroke: LiveStroke, i: number): number {
  return stroke.view!.getFloat32(stroke.pointAt! + i * STROKE_POINT_BYTES + 4) + stroke.dy;
}

function cutLive(
  strokes: LiveStroke[],
  heights: number[],
  slice: number,
  recorded: string[] | null,
): { stayed: LiveStroke[]; taken: LiveStroke[]; newIds: string[] } {
  const top = originOf(heights, slice);
  const bottom = top + heights[slice];
  const stayed: LiveStroke[] = [];
  const taken: LiveStroke[] = [];
  const newIds: string[] = [];
  let cursor = 0;
  for (const stroke of strokes) {
    const box = liveBounds(stroke);
    if (box.bottom < top || box.top >= bottom) {
      stayed.push(stroke);
      continue;
    }
    const decoded = decodeLive(stroke);
    if (whollyInside(decoded, top, bottom)) {
      taken.push(ownedStroke(stroke.id, decoded.points, decoded.widths, stroke.color));
      continue;
    }
    const pieces = split(decoded, top, bottom);
    let keptId = false;
    for (const piece of pieces) {
      let id: string;
      if (!piece.inside && !keptId) {
        id = stroke.id;
        keptId = true;
      } else if (recorded) {
        id = cursor < recorded.length ? recorded[cursor++] : stroke.id;
      } else {
        id = crypto.randomUUID();
        newIds.push(id);
      }
      const born = ownedStroke(id, piece.points, piece.widths, stroke.color);
      if (piece.inside) taken.push(born);
      else stayed.push(born);
    }
  }
  return { stayed, taken, newIds };
}

function shiftLiveFrom(strokes: LiveStroke[], y: number, dy: number) {
  for (const stroke of strokes) {
    for (let i = 0; i < stroke.n; i++) {
      const py = stroke.points ? stroke.points[i].y + stroke.dy : viewY(stroke, i);
      if (py >= y) {
        stroke.dy += dy;
        break;
      }
    }
  }
}

function encodeLive(paper: LivePaper): Uint8Array {
  const head: number[] = [MAGIC0, MAGIC1, MAGIC2, WRITER_VERSION];
  putI32(head, paper.pageWidth);
  putI32(head, paper.sliceHeight);
  putI32(head, paper.ids.length);
  for (let i = 0; i < paper.ids.length; i++) {
    putI32(head, paper.heights[i]);
    putId(head, paper.ids[i]);
  }
  const chunks: Uint8Array[] = [Uint8Array.from(head)];
  for (const stroke of paper.strokes) {
    if (stroke.n === 0) continue;
    const idBytes = utf8(stroke.id);
    const payloadLen = 2 + idBytes.length + 4 + 8 + stroke.n * STROKE_POINT_BYTES + 4;
    const rec = new Uint8Array(5 + payloadLen);
    const view = new DataView(rec.buffer);
    rec[0] = OP_APPEND;
    view.setInt32(1, payloadLen);
    let o = 5;
    view.setUint16(o, idBytes.length);
    rec.set(idBytes, o + 2);
    o += 2 + idBytes.length;
    view.setInt32(o, stroke.n);
    o += 4;
    const first = livePoint(stroke, 0);
    view.setBigInt64(o, BigInt(Math.trunc(first.t)));
    o += 8;
    for (let i = 0; i < stroke.n; i++) {
      const p = livePoint(stroke, i);
      putF32(view, o, p.x);
      putF32(view, o + 4, p.y);
      putF32(view, o + 8, p.pressure);
      putF32(view, o + 12, p.size);
      view.setInt16(o + 16, p.tiltX);
      view.setInt16(o + 18, p.tiltY);
      view.setInt32(o + 20, Math.trunc(p.t - first.t));
      putF32(view, o + 24, liveWidth(stroke, i));
      o += STROKE_POINT_BYTES;
    }
    view.setInt32(o, 0xff000000);
    chunks.push(rec);
  }
  const total = chunks.reduce((n, c) => n + c.length, 0);
  const out = new Uint8Array(total);
  let at = 0;
  for (const c of chunks) {
    out.set(c, at);
    at += c.length;
  }
  return out;
}

function tearRecord(slice: number, newIds: string[]): Uint8Array {
  const idParts = newIds.map(writeIdBytes);
  const idBytes = idParts.reduce((n, part) => n + part.byteLength, 0);
  const payload = new Uint8Array(5 + 4 + idBytes);
  const view = new DataView(payload.buffer);
  view.setUint8(0, TEAR_DELETE);
  view.setInt32(1, slice);
  view.setInt32(5, newIds.length);
  let o = 9;
  for (const part of idParts) {
    payload.set(part, o);
    o += part.byteLength;
  }
  const tear = new Uint8Array(5 + payload.byteLength);
  tear[0] = OP_TEAR;
  new DataView(tear.buffer).setInt32(1, payload.byteLength);
  tear.set(payload, 5);
  return tear;
}

function appendTear(src: Uint8Array, slice: number, newIds: string[]): Uint8Array {
  const tear = tearRecord(slice, newIds);
  const out = new Uint8Array(src.byteLength + tear.byteLength);
  out.set(src, 0);
  out.set(tear, src.byteLength);
  return out;
}

/**
 * Delete one page by appending the same tear the app writes.
 * Stroke points stay in the source log; only strokes that meet the page are split.
 */
export function appendPageDelete(bytes: ArrayBuffer | Uint8Array, pageId: string): Uint8Array {
  const src = asBytes(bytes);
  const paper = livePaper(src);
  const slice = paper.ids.indexOf(pageId);
  if (slice < 0) throw new ZdlFormatError("page not found");
  const cut = cutLive(paper.strokes, paper.heights, slice, null);
  return appendTear(src, slice, cut.newIds);
}

/** Tear record only. The caller can store source bytes plus this suffix without a second full copy. */
export function pageDeleteTear(bytes: ArrayBuffer | Uint8Array, pageId: string): Uint8Array {
  const src = asBytes(bytes);
  const paper = livePaper(src);
  const slice = paper.ids.indexOf(pageId);
  if (slice < 0) throw new ZdlFormatError("page not found");
  const cut = cutLive(paper.strokes, paper.heights, slice, null);
  return tearRecord(slice, cut.newIds);
}

/**
 * Same-notebook reorder: tear the page, close the gap, insert it at `finalIndex`,
 * then compact — the app's tearMoveInsert on one paper, then writeCompacted.
 * `finalIndex` is the page's index after the move.
 */
export function reorderPageLog(bytes: ArrayBuffer | Uint8Array, pageId: string, finalIndex: number): Uint8Array {
  const paper = livePaper(bytes);
  const slice = paper.ids.indexOf(pageId);
  if (slice < 0) throw new ZdlFormatError("page not found");
  if (finalIndex < 0 || finalIndex >= paper.ids.length) throw new ZdlFormatError("reorder index out of range");
  if (finalIndex === slice) return asBytes(bytes);
  let insertAt = slice < finalIndex ? finalIndex + 1 : finalIndex;
  if (insertAt === slice || insertAt === slice + 1) return asBytes(bytes);
  if (slice < insertAt) insertAt--;
  const id = paper.ids[slice];
  const height = paper.heights[slice];
  const oldOrigin = originOf(paper.heights, slice);
  const cut = cutLive(paper.strokes, paper.heights, slice, null);
  paper.strokes = cut.stayed;
  const gap = paper.heights[slice];
  shiftLiveFrom(paper.strokes, originOf(paper.heights, slice) + gap - 0.01, -gap);
  paper.heights.splice(slice, 1);
  paper.ids.splice(slice, 1);
  insertAt = Math.max(0, Math.min(insertAt, paper.heights.length));
  shiftLiveFrom(paper.strokes, originOf(paper.heights, insertAt) - 0.01, height);
  paper.heights.splice(insertAt, 0, height);
  paper.ids.splice(insertAt, 0, id);
  const shift = originOf(paper.heights, insertAt) - oldOrigin;
  for (const piece of cut.taken) {
    piece.dy += shift;
    paper.strokes.push(piece);
  }
  if (paper.ids.indexOf(id) < 0 || paper.heights.length !== paper.ids.length) {
    throw new ZdlFormatError("reorder dropped moved page");
  }
  return encodeLive(paper);
}

/**
 * Cross-notebook move. Destination is compacted after the page is installed.
 * Source keeps its history and appends the same delete tear the app writes.
 * `beforeId` null appends.
 */
export function movePageLogs(
  sourceBytes: ArrayBuffer | Uint8Array,
  destBytes: ArrayBuffer | Uint8Array,
  pageId: string,
  beforeId: string | null,
): { source: Uint8Array; dest: Uint8Array } {
  const source = livePaper(sourceBytes);
  const dest = livePaper(destBytes);
  const slice = source.ids.indexOf(pageId);
  if (slice < 0) throw new ZdlFormatError("page not found");
  if (dest.ids.includes(pageId)) throw new ZdlFormatError(`move refused: page ${pageId} already present`);
  const insertAt = beforeId == null ? dest.ids.length : dest.ids.indexOf(beforeId);
  if (beforeId != null && insertAt < 0) throw new ZdlFormatError("move refused: target page missing");
  const height = source.heights[slice];
  const oldOrigin = originOf(source.heights, slice);
  const cut = cutLive(source.strokes, source.heights, slice, null);
  shiftLiveFrom(dest.strokes, originOf(dest.heights, insertAt) - 0.01, height);
  dest.heights.splice(insertAt, 0, height);
  dest.ids.splice(insertAt, 0, pageId);
  const shift = originOf(dest.heights, insertAt) - oldOrigin;
  for (const piece of cut.taken) {
    piece.dy += shift;
    dest.strokes.push(piece);
  }
  if (dest.ids.indexOf(pageId) < 0) throw new ZdlFormatError("dest rewrite dropped moved page");
  return { source: appendTear(asBytes(sourceBytes), slice, cut.newIds), dest: encodeLive(dest) };
}
