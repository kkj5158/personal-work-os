import assert from "node:assert/strict";
import test from "node:test";
import { renderToStaticMarkup } from "react-dom/server";
import { JSDOM } from "jsdom";
import { LOG_ENTRIES } from "@/lib/log/entryProfiles";
import { EntryProfileDialog } from "./LogEntryProfiles";

test("all six accessible selectors show every owned profile in manager order, including duplicate names", () => {
  const ownerId = "test-owner";
  const profiles = Array.from({ length: 7 }, (_, index) => ({
    id: String(index),
    name: index < 2 ? "같은 이름" : `프로필 ${index}`,
    handle: `profile_${index}`,
    bio: "",
    avatar: null,
    revision: 1,
  }));
  const state = {
    ownerId, profiles, activeProfileId: "1", storageEnabled: false,
    entryProfiles: { ownerId, revision: 3, selections: { STUDY: "6" } },
  };
  const html = renderToStaticMarkup(<EntryProfileDialog entry="STUDY" state={state} scope="blog"
    close={() => {}} saved={() => {}} reload={async () => state} />);
  const { document } = new JSDOM(html).window;
  const selectors = [...document.querySelectorAll("select")];
  assert.equal(selectors.length, LOG_ENTRIES.length);
  for (const [index, [, label]] of LOG_ENTRIES.entries()) {
    const select = selectors[index];
    assert.equal(select.getAttribute("aria-label"), `${label} 진입 프로필`);
    assert.deepEqual([...select.options].map(option => option.value), ["", ...profiles.map(profile => profile.id)]);
    assert.notEqual(select.options[1].text, select.options[2].text);
  }
  assert.equal(document.querySelectorAll('[data-current="true"]').length, 1);
  assert.equal(selectors[3].value, "6");
  assert.ok(document.querySelector<HTMLButtonElement>('button[type="submit"]')?.disabled);
});
