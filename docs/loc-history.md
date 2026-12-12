# LOC history

Production net is measured with `scripts/net-loc.py` (or the same checker) against the branch base. Tests, docs, and scripts do not count. This branch is not a tip ship, so the tip table is unchanged until a tip is published.

## Device converge for web structure edits

Base: `83c1c6e` (`cursor/delete-503-memory-d4c4`).

| Change | production net | tests net |
| --- | ---: | ---: |
| Hand-back `converge_required` on the Boox | **+346** | +582 |

The production increase is the claim fields, the §3.7 apply path, disk verification, and the frozen-banner copy. It is above the design's +110 estimate because the apply path is a new class rather than a small edit inside `SyncEngine`.
