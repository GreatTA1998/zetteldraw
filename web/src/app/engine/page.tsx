"use client";

import { useEffect, useMemo, useState } from "react";
import { acceptPush, movePage, openEngine, type PageInk } from "@/lib/engine";

const EXPECTED = "9bf7914f591ee3306a2e5e194f0c6914f17d04ae536f12f74d29244fe491721a";

export default function EnginePage() {
  const [thumb, setThumb] = useState(96);
  const [ink, setInk] = useState<PageInk | null>(null);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  const [order, setOrder] = useState<string[]>([]);
  const [pushNote, setPushNote] = useState("Edits stay local until cloud is the live writer.");

  useEffect(() => {
    const engine = openEngine("teavm");
    let cancel = false;
    (async () => {
      try {
        const response = await fetch("/engine/scratchpad.zdl", { cache: "no-store" });
        if (!response.ok) throw new Error("Scratchpad copy is not available.");
        const bytes = new Uint8Array(await response.arrayBuffer());
        const opened = await engine.open(bytes);
        if (cancel) return;
        setInk(opened);
        setOrder(opened.pageIds);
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
    let at = 0;
    for (let s = 0; s < paint.counts.length; s++) {
      const n = paint.counts[s];
      if (n <= 0) continue;
      ctx.beginPath();
      ctx.moveTo(paint.xy[at], paint.xy[at + 1]);
      for (let i = 1; i < n; i++) ctx.lineTo(paint.xy[at + i * 2], paint.xy[at + i * 2 + 1]);
      ctx.stroke();
      at += n * 2;
    }
  }, [paint]);

  function tryPush() {
    const decision = acceptPush({ lease: "device", baseRev: 1, currentRev: 1 });
    setPushNote(decision.ok ? "Push accepted." : decision.reason);
  }

  function moveFirstDown() {
    if (order.length < 2) return;
    setOrder(movePage(order, order[0], 1));
  }

  return (
    <main style={{ padding: 16, fontFamily: "sans-serif", color: "#1b1b1b" }}>
      <h1 style={{ fontSize: 20 }}>Scratchpad engine</h1>
      <p>Cloud copy loads first. The live library is not written from this page.</p>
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
