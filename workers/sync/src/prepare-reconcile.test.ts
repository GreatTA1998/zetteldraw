/**
 * Prepare SoT smoke: 30 cloud zombie Ready rows the device does not hold
 * must be planned for tombstone; held Ready stays. Run: npm test
 */
import { planPrepareReconcile } from "./prepare-plan.ts";

function uuid(n: number): string {
  const hex = n.toString(16).padStart(12, "0");
  return `00000000-0000-4000-8000-${hex}`;
}

function hash(n: number): string {
  return n.toString(16).padStart(2, "0").repeat(32);
}

function assert(cond: unknown, msg: string): asserts cond {
  if (!cond) throw new Error(msg);
}

const heldId = uuid(1);
const heldHash = hash(1);
const live = [{ id: heldId, ink_hash: heldHash }];
for (let i = 0; i < 30; i++) {
  live.push({ id: uuid(100 + i), ink_hash: hash(100 + i) });
}
const plan = planPrepareReconcile(live, new Map([[heldId, heldHash]]));
assert(plan.tombstone.length === 30, `expected 30 tombstones, got ${plan.tombstone.length}`);
assert(plan.align.length === 0, "held hash already matches — no align");
assert(!plan.tombstone.includes(heldId), "held row must not be tombstoned");

const stale = planPrepareReconcile(
  [{ id: uuid(2), ink_hash: hash(9) }],
  new Map([[uuid(2), hash(2)]]),
);
assert(stale.align.length === 1 && stale.align[0]!.ink_hash === hash(2), "align stale cloud hash");
assert(stale.tombstone.length === 0, "held id must not tombstone");

const onlyZombies = planPrepareReconcile(
  Array.from({ length: 30 }, (_, i) => ({ id: uuid(200 + i), ink_hash: hash(200 + i) })),
  new Map([[uuid(1), hash(1)]]),
);
assert(onlyZombies.tombstone.length === 30, "all non-held zombies tombstoned");
assert(onlyZombies.align.length === 0, "no held rows among zombies");

console.log("prepare-reconcile: ok (30-zombie SoT plan)");
