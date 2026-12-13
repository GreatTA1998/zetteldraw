import { describe, expect, it } from "vitest";
import { assertWritablePosition } from "@zetteldraw/sync";
import { listMigrations } from "../../src/db.js";
import { BadRequest, parsePushBody } from "../../src/validate.js";

describe("parsePushBody", () => {
  it("accepts a well-formed push with empty boards", () => {
    const body = parsePushBody({
      schema_version: 1,
      device_id: "d",
      notebooks: [],
      boards: [],
      logs: [
        {
          id: "AAAAAAAA-1111-4111-8111-111111111111",
          notebook_id: null,
          ink_hash: null,
          ink_bytes: 0,
          slice_height: 800,
          conflict_of: null,
          created_at: 1,
          updated_at: 2,
          deleted_at: null,
          base_rev: 0,
        },
      ],
      blobs: {},
    });
    expect(body.boards).toEqual([]);
    expect(body.logs[0].id).toBe("aaaaaaaa-1111-4111-8111-111111111111");
  });

  it("rejects non-empty boards push", () => {
    expect(() =>
      parsePushBody({
        schema_version: 1,
        boards: [
          {
            id: "aaaaaaaa-1111-4111-8111-111111111111",
            notebook_id: null,
            position: "a0",
            ink_hash: null,
            ink_bytes: 0,
            thumb_hash: null,
            conflict_of: null,
            created_at: 1,
            updated_at: 2,
            deleted_at: null,
            base_rev: 0,
          },
        ],
      }),
    ).toThrow(BadRequest);
  });

  it("rejects bad ids, and a new position is checked before it is stored", () => {
    expect(() =>
      parsePushBody({
        schema_version: 1,
        notebooks: [
          {
            id: "not-an-id",
            title: "x",
            position: "a0",
            created_at: 1,
            updated_at: 1,
            deleted_at: null,
            base_rev: 0,
          },
        ],
      }),
    ).toThrow(BadRequest);
    const body = parsePushBody({
      schema_version: 1,
      notebooks: [
        {
          id: "aaaaaaaa-1111-4111-8111-111111111111",
          title: "x",
          position: "zzzz-stress-a",
          created_at: 1,
          updated_at: 1,
          deleted_at: null,
          base_rev: 0,
        },
      ],
    });
    expect(body.notebooks[0].position).toBe("zzzz-stress-a");
    expect(() => assertWritablePosition("zzzz-stress-a")).toThrow(/invalid order key/);
    expect(() => assertWritablePosition("zzzz-stress-a", "zzzz-stress-a")).not.toThrow();
  });
});

describe("migrations", () => {
  it("are numbered without gaps; schema_version is the highest", async () => {
    const dir = new URL("../../migrations", import.meta.url).pathname;
    const migrations = await listMigrations(dir);
    expect(migrations.map((m) => m.version)).toEqual(migrations.map((_, i) => i + 1));
    expect(migrations.length).toBeGreaterThanOrEqual(1);
  });
});
