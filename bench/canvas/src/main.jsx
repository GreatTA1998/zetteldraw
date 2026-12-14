// Loads public/strokes.json (a notebook exported through the Boox engine) into tldraw or Excalidraw
// as freehand shapes, laid out like zetteldraw's overview: COLUMNS pages per row at CARD px wide.
// window.bench exposes { readyMs, pan(step, frames) } to bench/run.mjs.
import { createRoot } from "react-dom/client";
import { Tldraw, compressLegacySegments, createShapeId } from "tldraw";
import "tldraw/tldraw.css";
import { Excalidraw } from "@excalidraw/excalidraw";
import "@excalidraw/excalidraw/index.css";

const COLUMNS = 8;
const CARD = 150;
const GAP = 6;
const app = new URLSearchParams(location.search).get("app");

/** Page frames in notebook units: x, y of each page's top-left. */
function layout(doc) {
  const zoom = CARD / doc.pageWidth;
  const gap = GAP / zoom;
  const rowHeight = Math.max(...doc.pages.map((p) => p.height)) + gap;
  const at = doc.pages.map((_, i) => ({ x: (i % COLUMNS) * (doc.pageWidth + gap), y: Math.floor(i / COLUMNS) * rowHeight }));
  return { zoom, at, height: Math.ceil(doc.pages.length / COLUMNS) * rowHeight };
}

const frames = () => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)));

/** Moves the view down by step screen px per frame and returns the frame intervals. */
async function panFrames(move, step, count) {
  const times = [];
  for (let i = 0; i < count; i++) {
    move(step);
    times.push(await new Promise(requestAnimationFrame));
  }
  return times.slice(1).map((t, i) => t - times[i]);
}

async function boot() {
  const doc = await (await fetch("/strokes.json")).json();
  const { zoom, at, height } = layout(doc);
  const root = createRoot(document.getElementById("root"));
  const ready = (pan) => frames().then(() => (window.bench = { readyMs: performance.now(), pan, height: height * zoom }));

  if (app === "tldraw") {
    const shapes = [];
    doc.pages.forEach((page, i) =>
      page.strokes.forEach((s) => {
        const points = [];
        const max = Math.max(...s.w, 1);
        for (let k = 0; k < s.w.length; k++) points.push({ x: s.xy[k * 2] - s.xy[0], y: s.xy[k * 2 + 1] - s.xy[1], z: s.w[k] / max });
        shapes.push({
          id: createShapeId(),
          type: "draw",
          x: at[i].x + s.xy[0],
          y: at[i].y + s.xy[1],
          props: { segments: compressLegacySegments([{ type: "free", points }]), isPen: true, isComplete: true, size: "s", color: "black", scale: max / 3.5 },
        });
      }),
    );
    root.render(
      <div style={{ position: "fixed", inset: 0 }}>
        <Tldraw
          hideUi
          options={{ maxShapesPerPage: 100000 }}
          onMount={(editor) => {
            editor.run(() => editor.createShapes(shapes), { history: "ignore" });
            editor.setCameraOptions({ zoomSteps: [zoom / 2, zoom, 1, 8] });
            editor.setCamera({ x: 0, y: 0, z: zoom });
            ready((step, count) =>
              panFrames((dy) => { const c = editor.getCamera(); editor.setCamera({ x: c.x, y: c.y - dy / zoom, z: zoom }); }, step, count),
            );
          }}
        />
      </div>,
    );
  } else {
    const elements = [];
    let seed = 1;
    doc.pages.forEach((page, i) =>
      page.strokes.forEach((s) => {
        const points = [];
        let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
        for (let k = 0; k < s.w.length; k++) {
          const px = s.xy[k * 2] - s.xy[0], py = s.xy[k * 2 + 1] - s.xy[1];
          points.push([px, py]);
          minX = Math.min(minX, px); minY = Math.min(minY, py); maxX = Math.max(maxX, px); maxY = Math.max(maxY, py);
        }
        const max = Math.max(...s.w, 1);
        elements.push({
          type: "freedraw", id: `s${seed}`, seed: seed++, version: 1, versionNonce: 1, isDeleted: false,
          x: at[i].x + s.xy[0], y: at[i].y + s.xy[1], width: maxX - minX, height: maxY - minY, angle: 0,
          strokeColor: "#111111", backgroundColor: "transparent", fillStyle: "solid", strokeWidth: max / 4, strokeStyle: "solid",
          roughness: 0, opacity: 100, groupIds: [], frameId: null, roundness: null, boundElements: null, updated: 1, link: null, locked: false,
          points, pressures: s.w.map((w) => w / max), simulatePressure: false, lastCommittedPoint: null,
        });
      }),
    );
    let api;
    root.render(
      <div style={{ position: "fixed", inset: 0 }}>
        <Excalidraw
          excalidrawAPI={(a) => (api = a)}
          initialData={{ elements, appState: { zoom: { value: zoom }, scrollX: 0, scrollY: 0, viewModeEnabled: true } }}
          onChange={() => {
            if (window.bench || !api) return;
            window.bench = "pending";
            ready((step, count) =>
              panFrames((dy) => { const s = api.getAppState(); api.updateScene({ appState: { scrollY: s.scrollY - dy / zoom } }); }, step, count),
            );
          }}
        />
      </div>,
    );
  }
}

boot();
