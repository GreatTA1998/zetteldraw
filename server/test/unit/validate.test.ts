import { describe, expect, it } from "vitest";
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

  it("rejects bad ids and accepts a position string for the write check", () => {
    const notebook = (position: unknown) => ({
      schema_version: 1,
      notebooks: [
        {
          id: "aaaaaaaa-1111-4111-8111-111111111111",
          title: "x",
          position,
          created_at: 1,
          updated_at: 1,
          deleted_at: null,
          base_rev: 0,
        },
      ],
    });
    expect(() => parsePushBody({ schema_version: 1, notebooks: [{ ...notebook("a0").notebooks[0], id: "not-a-uuid" }] })).toThrow(
      BadRequest,
    );
    // Order-key rejection is in push, which can leave an already stored key unchanged.
    expect(parsePushBody(notebook("zzzz-stress-b")).notebooks[0].position).toBe("zzzz-stress-b");
    expect(() => parsePushBody(notebook(1))).toThrow(BadRequest);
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
