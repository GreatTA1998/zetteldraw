import { describe, expect, it } from "vitest";
import { libraryError } from "./api";

describe("libraryError", () => {
  it("shows the server text on a 500", () => {
    expect(libraryError(500, { error: "internal" })).toBe("500: internal");
    expect(libraryError(500, { message: "invalid order key: zzzz-stress-b" })).toBe(
      "500: invalid order key: zzzz-stress-b",
    );
  });

  it("keeps the sign-in sentence when a 401 has no server text", () => {
    expect(libraryError(401, null)).toBe("Sign-in expired or was not accepted. Sign in again.");
  });
});
