import assert from "node:assert/strict";
import test from "node:test";
import { LOG_ENTRIES, logEntryChanges, logEntryForRoute, logLink, selectLogProfile } from "./entryProfiles";

test("the six LOG routes use independent entry keys and the training alias shares its key", () => {
  for (const [key, , path] of LOG_ENTRIES) assert.equal(logEntryForRoute(path), key);
  assert.equal(logEntryForRoute("/training"), "TRAINING");
  assert.equal(logEntryForRoute("/study?tab=log&date=2026-12-24"), "STUDY");
  for (const path of ["/study?tab=log&demo=1", "/study?tab=history", "/worklog", "/diet/note", "/workflow/attention"])
    assert.equal(logEntryForRoute(path), undefined);
});

test("entry priority falls through invalid links and preferences without changing the live selection", () => {
  const profiles = [{id: "A"}, {id: "B"}, {id: "C"}];
  assert.equal(selectLogProfile(profiles, ["C", "A", "B"]), "C");
  assert.equal(selectLogProfile(profiles, ["unowned", "A", "C", "B"]), "A");
  assert.equal(selectLogProfile(profiles, [null, "deleted", "C", "B"]), "C");
  assert.equal(selectLogProfile(profiles, [null, null, null, "B"]), "B");
  assert.equal(selectLogProfile(profiles, [null]), "A");
  assert.equal(selectLogProfile([], ["A"]), null);
});

test("preference changes preserve omissions, explicit clearing and repeated profile IDs", () => {
  assert.deepEqual(logEntryChanges({STUDY: "A", MONEY: "B"}, {STUDY: null, MONEY: "B", DIET: "B", WORK: "B"}),
    {STUDY: null, DIET: "B", WORK: "B"});
  assert.deepEqual(logEntryChanges({}, {BLOG: null}), {});
});

test("a deep link accepts only complete UUIDs", () => {
  const id = "A1070000-0000-4000-8000-000000000001";
  assert.deepEqual(logLink(new URLSearchParams({profileId: id, postId: "invalid"})),
    {profileId: id.toLowerCase(), postId: null});
  assert.equal(logLink(new URLSearchParams({profileId: "-".repeat(36)})).profileId, null);
});
