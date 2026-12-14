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
