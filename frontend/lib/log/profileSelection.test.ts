import assert from "node:assert/strict";
import test from "node:test";
import { JSDOM } from "jsdom";
import {
  activateWebLogProfile, rememberWebLogSelection, webLogSelection, type State,
} from "./api";

test("the shared journal carries a valid profile in this browser session without a server write", async () => {
  const dom = new JSDOM("", { url: "http://localhost/blog" });
  const previous = globalThis.window;
  Object.assign(globalThis, { window: dom.window });
  const profiles = ["p1", "p2", "p3"].map(id => ({
    id, name: id, handle: id, bio: "", avatar: null, revision: 1,
  }));
  const blog: State = { ownerId: "synthetic", profiles, activeProfileId: "p1", storageEnabled: false, sharedJournal: true };
  const diet = { ...blog, activeProfileId: "p2" };
  try {
    const selected = await activateWebLogProfile(blog, "p3", "blog");
    rememberWebLogSelection(selected);
    assert.equal(blog.activeProfileId, "p1");
    assert.equal(webLogSelection(diet).activeProfileId, "p3");
    assert.equal(webLogSelection(diet, "p1").activeProfileId, "p1");
    assert.equal(webLogSelection(diet, "unknown").activeProfileId, "p3");
    assert.equal(webLogSelection({ ...diet, ownerId: "someone-else" }).activeProfileId, "p2");
    assert.equal(webLogSelection({ ...diet, profiles: profiles.slice(0, 2) }).activeProfileId, "p2");
    assert.equal(webLogSelection({ ...diet, sharedJournal: false }).activeProfileId, "p2");
    await assert.rejects(() => activateWebLogProfile(diet, "unknown", "diet"));
  } finally {
    if (previous === undefined) Reflect.deleteProperty(globalThis, "window");
    else Object.assign(globalThis, { window: previous });
    dom.window.close();
  }
});
