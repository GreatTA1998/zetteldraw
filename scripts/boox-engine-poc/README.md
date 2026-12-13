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
- JS heap after paint: 742 MB cold, 445 MB on the next load in the same profile.
