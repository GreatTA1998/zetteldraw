import { describe, expect, it } from "vitest";
import type pg from "pg";
import { listNotebooks } from "../../src/web.js";

describe("web notebook list", () => {
  it("lists notebooks without reading log bytes", async () => {
    const queries: string[] = [];
    const pool = {
      query: async (sql: string) => {
        queries.push(sql);
        if (sql.includes("FROM notebooks n")) {
          return {
            rows: [{
              id: "11111111-1111-1111-1111-111111111111",
              title: "Notes",
              position: "a0",
              parent_id: null,
              archived: false,
              updated_at: 5,
              rev: 2,
            }],
          };
        }
        return { rows: [{ notebook_id: null, ink_hash: "ab".repeat(32), updated_at: 9 }] };
      },
    } as unknown as pg.Pool;
    const notebooks = await listNotebooks(pool, { kind: "user", userId: "u1" });
    expect(notebooks[0]).toMatchObject({ id: "scratchpad", page_count: -1 });
    expect(notebooks[1]).toMatchObject({ title: "Notes", page_count: 0 });
    expect(queries.join("\n")).not.toMatch(/ink_hash IS NOT NULL/);
  });
});
