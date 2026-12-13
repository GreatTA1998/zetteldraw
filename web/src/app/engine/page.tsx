"use client";

import { useEffect, useMemo, useState } from "react";
import { api, notebookInkUrl, SCRATCHPAD, type Notebook, type WriterStatus } from "@/lib/api";
import { acceptPush, movePage, openEngine, pageSlice, rewriteLog, type PageInk } from "@/lib/engine";

const EXPECTED = "9bf7914f591ee3306a2e5e194f0c6914f17d04ae536f12f74d29244fe491721a";

async function loadScratchpad(): Promise<{ bytes: Uint8Array; source: string; rev: number | null }> {
  try {
    const cloud = await fetch(notebookInkUrl(SCRATCHPAD), { cache: "no-store" });
    if (cloud.ok) {
      const notebooks = await api.session().then((session) =>
        session.authenticated ? fetch("/api/zd/notebooks", { cache: "no-store" }) : null,
      );
      let rev: number | null = null;
      if (notebooks?.ok) {
        const body = (await notebooks.json()) as { notebooks?: Notebook[] } | Notebook[];
        const list = Array.isArray(body) ? body : body.notebooks ?? [];
        rev = list.find((item) => item.id === SCRATCHPAD || item.kind === "scratchpad")?.rev ?? null;
      }
      return { bytes: new Uint8Array(await cloud.arrayBuffer()), source: "cloud", rev };
    }
  } catch {
    // Cloud is first. The read-only copy is the fallback when the session or server is absent.
  }
  const local = await fetch("/engine/scratchpad.zdl", { cache: "no-store" });
  if (!local.ok) throw new Error("Scratchpad copy is not available.");
  return { bytes: new Uint8Array(await local.arrayBuffer()), source: "read-only copy", rev: null };
}

export default function EnginePage() {
  const [thumb, setThumb] = useState(96);
  const [ink, setInk] = useState<PageInk | null>(null);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  const [order, setOrder] = useState<string[]>([]);
  const [pushNote, setPushNote] = useState("Edits stay local until cloud is the live writer.");
  const [source, setSource] = useState("");
  const [loadedRev, setLoadedRev] = useState<number | null>(null);
  const [notebooks, setNotebooks] = useState<Notebook[]>([]);
  const [movedId, setMovedId] = useState<string | null>(null);

  useEffect(() => {
    const engine = openEngine("teavm");
    let cancel = false;
    (async () => {
      try {
        const loaded = await loadScratchpad();
        const opened = await engine.open(loaded.bytes);
        if (cancel) return;
        setInk(opened);
        setOrder(opened.pageIds);
        setSource(loaded.source);
        setLoadedRev(loaded.rev);
        try {
          const response = await fetch("/api/zd/notebooks", { cache: "no-store" });
          if (response.ok) {
            const body = (await response.json()) as { notebooks?: Notebook[] } | Notebook[];
            setNotebooks(Array.isArray(body) ? body : body.notebooks ?? []);
          }
        } catch {
          setNotebooks([]);
        }
      } catch (err) {
        if (!cancel) setError(err instanceof Error ? err.message : String(err));
      } finally {
        if (!cancel) setLoading(false);
        engine.close();
      }
    })();
    return () => {
      cancel = true;
      engine.close();
    };
  }, []);

  const paint = useMemo(() => ink, [ink]);

  useEffect(() => {
    if (!paint) return;
    const canvas = document.getElementById("engine-page") as HTMLCanvasElement | null;
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;
    ctx.fillStyle = "#f7f4ee";
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.strokeStyle = "#1b1b1b";
    ctx.lineWidth = 1.2;
    const slice = pageSlice(paint, paint.pageIds[0] ?? "");
    if (!slice) return;
    let point = slice.pointAt;
    for (let s = slice.from; s < slice.to; s++) {
      const n = paint.counts[s] ?? 0;
      if (n <= 0) continue;
      ctx.beginPath();
      ctx.moveTo(paint.xy[point * 2], paint.xy[point * 2 + 1]);
      for (let i = 1; i < n; i++) ctx.lineTo(paint.xy[(point + i) * 2], paint.xy[(point + i) * 2 + 1]);
      ctx.stroke();
      point += n;
    }
  }, [paint]);

  async function tryPush() {
    let writer: WriterStatus | null = null;
    let currentRev = loadedRev;
    try {
      writer = await fetch("/api/zd/writer", { cache: "no-store" }).then((response) =>
        response.ok ? response.json() : null,
      );
      const response = await fetch("/api/zd/notebooks", { cache: "no-store" });
      if (response.ok) {
        const body = (await response.json()) as { notebooks?: Notebook[] } | Notebook[];
        const list = Array.isArray(body) ? body : body.notebooks ?? [];
        currentRev = list.find((item) => item.kind === "scratchpad")?.rev ?? currentRev;
      }
    } catch {
      writer = null;
    }
    const decision = acceptPush({
      lease: writer?.state === "cloud_live" ? "cloud" : "device",
      baseRev: loadedRev ?? -1,
      currentRev: currentRev ?? -2,
    });
    if (!decision.ok) {
      setPushNote(decision.reason);
      return;
    }
    const pageId = movedId ?? order[0];
    const index = order.indexOf(pageId);
    if (index < 0) {
      setPushNote("Nothing to push.");
      return;
    }
    try {
      const pages = await fetch(`/api/zd/notebooks/${SCRATCHPAD}/pages`, { cache: "no-store" });
      if (!pages.ok) throw new Error("Could not read the Scratchpad log.");
      const log = (await pages.json()) as { ink_hash: string; rev: number };
      const ink = await fetch(notebookInkUrl(SCRATCHPAD, log.rev), { cache: "no-store" });
      if (!ink.ok) throw new Error("Could not read Scratchpad ink.");
      const before = index === 0 ? null : order[index - 1] ?? null;
      const next = await rewriteLog(new Uint8Array(await ink.arrayBuffer()), "reorder", pageId, before);
      await api.commitLog(SCRATCHPAD, next.bytes, log.ink_hash, log.rev);
      setPushNote("Pushed the page order with the loaded rev.");
    } catch (err) {
      setPushNote(err instanceof Error ? err.message : "Push failed.");
    }
  }

  function moveFirstDown() {
    if (order.length < 2) return;
    setMovedId(order[0]);
    setOrder(movePage(order, order[0], 1));
  }

  return (
    <main style={{ padding: 16, fontFamily: "sans-serif", color: "#1b1b1b" }}>
      <h1 style={{ fontSize: 20 }}>Scratchpad engine</h1>
      <p>Cloud copy loads first. The live library is not written unless cloud holds the writer lease and the loaded rev still matches.</p>
      {source && <p>Loaded from {source}{loadedRev != null ? ` · rev ${loadedRev}` : ""}.</p>}
      {notebooks.length > 0 && (
        <ul>
          {notebooks.map((notebook) => (
            <li key={notebook.id}>
              {notebook.parent_id ? "↳ " : ""}
              {notebook.title || notebook.id}
            </li>
          ))}
        </ul>
      )}
      {loading && <p>Loading the Scratchpad…</p>}
      {error && <p role="alert">{error}</p>}
      {ink && (
        <>
          <p>
            Page 1 digest {ink.digest === EXPECTED ? "matches" : "differs"} · {order.length} pages · replay{" "}
            {ink.replayMs.toFixed(0)} ms
          </p>
          <canvas id="engine-page" width={1264} height={400} style={{ width: "100%", maxWidth: 1264, background: "#f7f4ee" }} />
          <label style={{ display: "block", marginTop: 12 }}>
            Thumbnail size {thumb}
            <input
              type="range"
              min={48}
              max={180}
              value={thumb}
              onChange={(event) => setThumb(Number(event.target.value))}
              style={{ marginLeft: 8 }}
            />
          </label>
          <div style={{ display: "flex", flexWrap: "wrap", gap: 8, marginTop: 8 }}>
            {order.map((id, index) => (
              <div
                key={id}
                style={{
                  width: thumb,
                  height: thumb * 0.7,
                  border: "1px solid #c8c2b8",
                  fontSize: 11,
                  padding: 4,
                  overflow: "hidden",
                }}
              >
                {index + 1}
                <div>{id.slice(0, 8)}</div>
              </div>
            ))}
          </div>
          <button type="button" onClick={moveFirstDown} style={{ marginTop: 12 }}>
            Move first page down
          </button>
          <button type="button" onClick={tryPush} style={{ marginLeft: 8 }}>
            Try push
          </button>
          <p>{pushNote}</p>
        </>
      )}
    </main>
  );
}
