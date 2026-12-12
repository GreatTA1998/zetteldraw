/**
 * One notebook tree rule, matching RoomBoardRepository.shownParent / isAbove.
 * A missing or looping parent is shown at the top level.
 */

export interface TreeRow {
  id: string;
  parent_id: string | null;
}

export function isAbove(rows: Map<string, TreeRow>, id: string, from: string): boolean {
  const seen = new Set<string>();
  let cursor: string | null = from;
  while (cursor && rows.has(cursor) && !seen.has(cursor)) {
    seen.add(cursor);
    if (cursor === id) return true;
    cursor = rows.get(cursor)?.parent_id ?? null;
  }
  return false;
}

export function shownParent(rows: Map<string, TreeRow>, id: string): string | null {
  const row = rows.get(id);
  if (!row?.parent_id || !rows.has(row.parent_id) || isAbove(rows, id, row.parent_id)) return null;
  return row.parent_id;
}
