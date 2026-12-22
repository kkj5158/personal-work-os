import assert from "node:assert/strict";
import test from "node:test";
import { MAX_CONTINUATIONS, nextPartDisabled, submittedParts } from "./threadParts";

test("publishes filled continuation fields in order and ignores trailing blanks", () => {
  assert.deepEqual(submittedParts(["가", "나", " ", ""]), ["가", "나"]);
  assert.deepEqual(submittedParts(["", " "]), []);
});

test("rejects blank gaps and keeps the add control disabled until the current part is ready", () => {
  assert.equal(submittedParts(["가", "", "다"]), null);
  assert.ok(nextPartDisabled([], false));
  assert.ok(nextPartDisabled(["가", ""], true));
  assert.ok(nextPartDisabled(Array(MAX_CONTINUATIONS).fill("글"), true));
  assert.equal(nextPartDisabled([], true), "");
});
