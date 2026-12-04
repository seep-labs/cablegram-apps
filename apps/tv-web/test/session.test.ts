import { describe, expect, it } from "vitest";
import { householdOf } from "../src/session";

const token = (payload: object) =>
  `h.${Buffer.from(JSON.stringify(payload)).toString("base64url")}.s`;

describe("householdOf", () => {
  it("reads the household of a TV sign-in's token", () => {
    // "~~~>" and "???" make the base64url payload contain "-" and "_".
    const id = "7f3c2a10-8d4b-4e1a-9c55-0b1d2e3f4a5b";
    expect(householdOf(token({ household_id: id, note: "~~~>???" }))).toBe(id);
  });
  it("is undefined for a token without one or an unreadable token", () => {
    expect(householdOf(token({ sub: "x" }))).toBeUndefined();
    expect(householdOf("not-a-token")).toBeUndefined();
    expect(householdOf("a.%%%.b")).toBeUndefined();
  });
});
