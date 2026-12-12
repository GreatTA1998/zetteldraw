# LOC history

Production net is measured with `scripts/net-loc.py` (or the same checker) against the branch base. Tests, docs, and scripts do not count. This branch is not a tip ship, so the tip table is unchanged until a tip is published.

## Device converge for web structure edits

Base: `b322b97`, the merge of `83c1c6e` (`cursor/delete-503-memory-d4c4`) and live tip `c32f60c` (v279, `cursor/tip-436d`). Both commits are ancestors of this branch.

| Change | production net | tests net |
| --- | ---: | ---: |
| Hand-back `converge_required` on the Boox | **+214** | see checker |

The first cut was +346 against `83c1c6e`. This cut deletes `PageOrderConverge` and applies the page order inside `SyncEngine` with `deletePage`, `commitPendingDelete`, `placePageBefore`, and the existing CLAIM_ADOPT pull. The remaining production lines are the claim fields and retry, the base install, the delete and longest-subsequence moves, the writer drain, the on-disk verify, the crash hook, and the frozen banner. Those pieces stay because dropping any of them drops a Hand-back guarantee or the crash-resume test.
