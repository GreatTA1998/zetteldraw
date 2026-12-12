import type postgres from "postgres";
import type { InkStore } from "./ink";

type Sql = ReturnType<typeof postgres>;

export type BackupMissing = { table: "boards" | "notebook_logs"; id: string; ink_hash: string };

export interface BackupStatus {
  ok: boolean;
  ready_for_device_restore: boolean;
  notebooks: number;
  boards_with_ink: number;
  logs_with_ink: number;
  missing: BackupMissing[];
  note: string;
}

/** Same restore gate as server web.backupStatus — Heads every restore-critical hash in R2. */
export async function backupStatus(sql: Sql, ink: InkStore, userId: string): Promise<BackupStatus> {
  const notebooks = await sql<{ n: number }[]>`
    SELECT count(*)::int AS n FROM notebooks n
    WHERE n.deleted_at IS NULL
      AND EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = 'notebooks' AND o.row_id = n.id AND o.user_id = ${userId})`;

  const boards = await sql<{ id: string; ink_hash: string }[]>`
    SELECT b.id, b.ink_hash FROM boards b
    WHERE b.deleted_at IS NULL AND b.conflict_of IS NULL AND b.ink_hash IS NOT NULL
      AND EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = 'boards' AND o.row_id = b.id AND o.user_id = ${userId})
      AND NOT EXISTS (
        SELECT 1 FROM notebook_logs l
        WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL
          AND EXISTS (SELECT 1 FROM row_owners o2 WHERE o2.table_name = 'notebook_logs' AND o2.row_id = l.id AND o2.user_id = ${userId})
          AND ((b.notebook_id IS NULL AND l.notebook_id IS NULL)
               OR (b.notebook_id IS NOT NULL AND l.notebook_id = b.notebook_id))
      )`;

  const logs = await sql<{ id: string; ink_hash: string }[]>`
    SELECT l.id, l.ink_hash FROM notebook_logs l
    WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL
      AND EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = 'notebook_logs' AND o.row_id = l.id AND o.user_id = ${userId})`;

  const missing: BackupMissing[] = [];
  const present = new Map<string, boolean>();
  const has = async (hash: string) => {
    const cached = present.get(hash);
    if (cached !== undefined) return cached;
    const ok = await ink.has(hash);
    present.set(hash, ok);
    return ok;
  };
  for (const row of boards) {
    if (!(await has(row.ink_hash))) missing.push({ table: "boards", id: row.id, ink_hash: row.ink_hash });
  }
  for (const row of logs) {
    if (!(await has(row.ink_hash))) missing.push({ table: "notebook_logs", id: row.id, ink_hash: row.ink_hash });
  }

  const uncoveredBoards = boards.length;
  const ok = missing.length === 0;
  const ready = ok && uncoveredBoards === 0;
  return {
    ok,
    ready_for_device_restore: ready,
    notebooks: notebooks[0]?.n ?? 0,
    boards_with_ink: uncoveredBoards,
    logs_with_ink: logs.length,
    missing,
    note: ready
      ? "All restore-critical ink blobs are in object storage. A fresh signed-in device can pull them."
      : uncoveredBoards > 0
        ? "Uncovered page blob(s) remain — run Prepare transfer on the live Boox."
        : "Some restore-critical ink hashes are in Postgres but missing from object storage.",
  };
}
