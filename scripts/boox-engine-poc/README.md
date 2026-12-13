# Boox engine page-1 PoC

Throwaway. Delete this directory to remove the experiment. Boox sources under `app/` are not modified.

Compile the existing `NotebookPaper`, `InkRenderer`, and `InkFileStore` against the stubs in `poc/stubs`, then digest page 1 of a local `.zdl` copy.

```bash
./scripts/boox-engine-poc/build.sh
mkdir -p scripts/boox-engine-poc/local
cp /path/to/copy.zdl scripts/boox-engine-poc/local/scratchpad.zdl   # local copy only; do not commit
java -cp scripts/boox-engine-poc/build/classes com.zetteldraw.poc.PageDigest scripts/boox-engine-poc/local/scratchpad.zdl
npx --yes http-server -p 8766
# open http://127.0.0.1:8766/scripts/boox-engine-poc/web/index.html
```

The browser page loads CheerpJ from its CDN. It reads the local copy. It does not call the sync server and does not write a notebook.

CheerpJ is free for evaluation. A public product would need their licence.

The page calls `cheerpjInit({ version: 17 })`. The default runtime is Java 8, and these classes are compiled for Java 17. The local server must support HTTP Range requests. Python `http.server` does not.

Measured 13 Dec 2026 on a local copy of Scratchpad `7bfe058f…` (32,413,055 bytes), Fly classes at `daf9ded`:

- Desktop JVM replay: 554 ms. Page 1: 70 slices, 16,599 strokes, 176 strokes, 7,494 points, sha256 `9bf7914f591ee3306a2e5e194f0c6914f17d04ae536f12f74d29244fe491721a`.
- CheerpJ matched that digest. Replay inside the tab: 3,278 ms cold, 2,777 ms warm.
- Cold page to painted page 1: 9.6 s. CheerpJ CDN download: 1,593,734 encoded bytes. `engine.jar`: 35,051 bytes.
- JS heap after paint: 742 MB cold, 445 MB on the next load in the same profile. Those are uncollected peaks. After a forced GC, Scratchpad retained JS heap was about 106 MB.

Lean page, same digest, one replay, page-1 points packed once:

```bash
# open http://127.0.0.1:8766/scripts/boox-engine-poc/web/lean.html
# stages: .../lean-stages.html
java -cp scripts/boox-engine-poc/build/classes com.zetteldraw.poc.HeapProbe scripts/boox-engine-poc/local/scratchpad.zdl
```

13 Dec 2026, headless Chrome, `performance.memory` after `gc()`:

- CheerpJ library retained: 30.4 MB. Reading the 32.4 MB log retained: 105.2 MB. Held paper after replay retained: 219.7 MB. After the paper is dropped, one GC left 105.4 MB; a second GC left 69.5 MB.
- Peak during that replay: 774 MB. Desktop JVM retained replay: 89.2 MB. Desktop used-heap peak during replay, three runs: 270 MB, 315 MB, 433 MB.
- Small log 81,022 bytes: held replay retained 36.7 MB, peak 54.1 MB. Medium log 1,973,991 bytes: held replay retained 49.2 MB, peak 67.6 MB.
- Warm first paint, Scratchpad: 5,114 ms. Replay inside the tab: 2,828 ms. The earlier two-replay page was about 8.4 s warm.
- A stream read into one `byte[]` did not lower the retained read heap. `Files.readAllBytes` stayed.
- CheerpJ `Runtime` reported a fixed 1 GB used / 2 GB max at every stage. That meter is not the heap.

Scratchpad cannot sit in a small multiple of 20 MB plus the CheerpJ baseline while the paper stays open. The 20 MB figure is the create-page file-size tip, not a measured heap. The desktop engine already retains 89 MB for this log.
