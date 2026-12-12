# LOC history

Production net is measured with `scripts/net-loc.py` (or the same checker) against the branch base. Tests, docs, and scripts do not count. This branch is not a tip ship, so the tip table is unchanged until a tip is published.

## Device converge for web structure edits

Base: `b322b97`, the merge of `83c1c6e` (`cursor/delete-503-memory-d4c4`) and live tip `c32f60c` (v279, `cursor/tip-436d`). Both commits are ancestors of this branch.

| Change | production net | tests net |
| --- | ---: | ---: |
| In-place `converge_required` (superseded) | +214 | +581 |
| Stage sidecars, install only after `converged_rev` | **+369** | +927 |
| Keep the staging-failure banner across the lease poll | **+369** (this change +0) | +932 |

The staged path deletes the in-place base install, the pre-claim repository loops, the writer drain, and the all-sheet scan. Against the previous head `adf10e7` the rework is production +155 (raw +271/−116): the deleted in-place path is smaller than the manifest, conservation checks, sidecar install, and resume. Against `b322b97` the production net is +369, above the previous +214.
