import assert from "node:assert/strict";
import test from "node:test";
import { JSDOM } from "jsdom";
import { renderToStaticMarkup } from "react-dom/server";
import type { Profile } from "@/lib/log/api";
import { LogProfileShortcuts } from "./LogProfileShortcuts";

test("LOG shows the first five manager profiles and identifies an active sixth profile", () => {
  const profiles: Profile[] = Array.from({ length: 6 }, (_, index) => ({
    id: String(index + 1),
    name: `합성 프로필 ${index + 1}`,
    handle: `qa${index + 1}`,
    avatar: null,
    bio: "",
    revision: 1,
  }));
  for (const count of [1, 5, 6]) {
    const active = profiles[count - 1];
    const html = renderToStaticMarkup(
      <LogProfileShortcuts
        owner="synthetic"
        profiles={profiles.slice(0, count)}
        active={active}
        activate={() => {}}
        manage={() => {}}
      />,
    );
    const dom = new JSDOM(html);
    try {
      const shortcuts = [...dom.window.document.querySelectorAll(".profile-shortcut")];
      assert.deepEqual(
        shortcuts.map((shortcut) => shortcut.getAttribute("aria-label")),
        profiles.slice(0, Math.min(5, count)).map((profile) => `${profile.name} (@${profile.handle})`),
      );
      const selected = dom.window.document.querySelector(".profile-shortcut[aria-pressed=true]");
      assert.equal(selected?.getAttribute("aria-label"), count < 6 ? `${active.name} (@${active.handle})` : undefined);
      const manager = dom.window.document.querySelector(".profile-shortcut-manager");
      assert.match(manager?.getAttribute("aria-label") ?? "", new RegExp(`현재 ${active.name}`));
    } finally {
      dom.window.close();
    }
  }
});
