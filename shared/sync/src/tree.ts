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

/** Boox title rule: trim, collapse whitespace, reject blank. */
export function cleanNotebookTitle(title: string): string | null {
  const clean = title.trim().replace(/\s+/g, " ");
  return clean.length === 0 ? null : clean;
}

export interface MenuNotebook {
  id: string;
  kind: "scratchpad" | "notebook";
  title: string;
  parent_id?: string | null;
  archived?: boolean;
}

export interface MenuRow {
  id: string;
  title: string;
  depth: number;
}

/** Indented rows for the one notebook menu. `skip` omits those ids and, when walking, their children stay hidden because the walk never enters a skipped id. */
export function notebookMenuRows(
  notebooks: MenuNotebook[],
  opts: { archived: boolean; skip?: ReadonlySet<string>; includeScratchpad?: boolean },
): MenuRow[] {
  const skip = opts.skip ?? new Set<string>();
  const rows: MenuRow[] = [];
  if (opts.includeScratchpad) {
    const scratch = notebooks.find((n) => n.kind === "scratchpad");
    if (scratch && !skip.has(scratch.id)) rows.push({ id: scratch.id, title: scratch.title, depth: 0 });
  }
  const visible = notebooks.filter(
    (n) => n.kind === "notebook" && Boolean(n.archived) === opts.archived && !skip.has(n.id),
  );
  const ids = new Set(visible.map((n) => n.id));
  const walk = (parent: string | null, depth: number) => {
    for (const n of visible) {
      const shown = n.parent_id && ids.has(n.parent_id) ? n.parent_id : null;
      if (shown !== parent) continue;
      rows.push({ id: n.id, title: n.title, depth });
      walk(n.id, depth + 1);
    }
  };
  walk(null, 0);
  return rows;
}

/** Self and every descendant, for Place under. */
export function subtreeIds(notebooks: MenuNotebook[], id: string): Set<string> {
  const ids = new Set<string>([id]);
  const stack = [id];
  while (stack.length) {
    const parent = stack.pop()!;
    for (const n of notebooks) {
      if (n.kind === "notebook" && (n.parent_id ?? null) === parent && !ids.has(n.id)) {
        ids.add(n.id);
        stack.push(n.id);
      }
    }
  }
  return ids;
}
