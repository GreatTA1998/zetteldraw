# Ink page space (fixed coords + viewport map)

**Guarantee:** strokes in Ready `.zdl` live in **fixed notebook page coordinates**. Devices only **map** that page into the viewport (letterbox / scale-to-fit). Device pixels are never baked into the log.

Canonical page (Go 7 Color II drawing area): **1264×1420** (`PageSpace.WIDTH` / `HEIGHT`). New slices use `HEIGHT`; existing slice heights in the log stay as stored.

## Mapping

`PageSpace.fit(viewW, viewH)`:

- `scale = min(1, min(viewW/WIDTH, viewH/HEIGHT))` — never upscale
- `originX = (viewW - WIDTH·scale) / 2` — center when the page is narrower than the view

| Case | Behavior |
| --- | --- |
| Smaller page on bigger device (e.g. Go 7 notebook on Note Air 6C) | `scale = 1`, page imprints as-is, horizontally centered (letterbox) |
| Bigger page on smaller device | Uniform shrink; stroke geometry undistorted |
| Go 7 native viewport | `scale = 1`, `originX = 0` |

TouchHelper limit rect is the mapped page strip. Pen points convert through `toPageX` / `toPageY` before append; freeze bitmaps render in page space and are scaled only for the surface.

## Dad test (Note Air 6C)

1. Install tip from https://zetteldraw.com/apk (debug.keystore install-over).
2. Open a notebook authored on Go 7 (Hand off / restore).
3. Page should appear **centered**, same aspect as on Go 7 — not stretched to the Note Air width. Circles stay circles.
