/** Pure Prepare SoT plan — keep/align held ids, tombstone the rest. */
export function planPrepareReconcile(
  live: Array<{ id: string; ink_hash: string }>,
  heldById: Map<string, string>,
): { align: Array<{ id: string; ink_hash: string }>; tombstone: string[] } {
  const align: Array<{ id: string; ink_hash: string }> = [];
  const tombstone: string[] = [];
  for (const row of live) {
    const heldHash = heldById.get(row.id);
    if (heldHash) {
      if (row.ink_hash !== heldHash) align.push({ id: row.id, ink_hash: heldHash });
      continue;
    }
    tombstone.push(row.id);
  }
  return { align, tombstone };
}
