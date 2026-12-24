import { test } from "node:test";
import assert from "node:assert/strict";
import { JSDOM } from "jsdom";
import { act } from "react";
import { createRoot } from "react-dom/client";
import { AttachmentQueue } from "../../lib/log/attachments";
import { LogPhotoPicker } from "./LogPhotoPicker";

test("Tab switching, mixed selection, paging and reopening reuse previews without original requests", async t => {
  const { window } = new JSDOM("<div id='root'></div>", { url: "https://example.invalid/" });
  const doc = window.document;
  window.HTMLDialogElement.prototype.showModal = function() { this.open = true; };
  window.HTMLDialogElement.prototype.close = function() { this.open = false; };
  const props = { window, document: doc, HTMLElement: window.HTMLElement, IS_REACT_ACT_ENVIRONMENT: true };
  const before = Object.getOwnPropertyDescriptors(globalThis);
  Object.assign(globalThis, props);
  const root = createRoot(doc.getElementById("root")!);
  t.after(async () => {
    await act(async () => root.unmount());
    window.close();
    for (const k of Object.keys(props)) {
      if (before[k]) Object.defineProperty(globalThis, k, before[k]);
      else Reflect.deleteProperty(globalThis, k);
    }
  });
  const calls: string[] = [];
  let removed = false;
  t.mock.method(globalThis, "fetch", async (input: string) => {
    const url = new URL(input, "https://example.invalid/");
    calls.push(url.pathname + url.search);
    if (url.searchParams.get("view") === "thumb" || url.pathname.endsWith("/thumbnail"))
      return new Response("preview", { headers: { "Content-Type": "image/jpeg" } });
    if (url.pathname.endsWith("/daily"))
      return Response.json({items: removed ? [] : [
        { source: "daily", id: "one", date: "2026-12-24", time: "11:20:00" },
      ], older: null});
    if (url.pathname.endsWith("/picker")) {
      const older = url.searchParams.has("older");
      return Response.json({items: [{
        clientMediaId: older ? "two" : "one", imageRef: "ok",
        capturedDate: older ? "2026-12-22" : "2026-12-23",
        capturedAt: "2026-12-23T03:00:00Z", offsetMinutes: 540,
      }], older: older ? null : "2026-12-23"});
    }
    throw Error("unexpected request");
  });
  const queue = new AttachmentQueue(async () => { throw Error("no upload"); }, () => {});
  const open = async (owner: string) => act(async () => {
    root.render(<LogPhotoPicker queue={queue} owner={owner} onClose={() => {}}/>);
  });
  const click = async (label: string) => {
    const button = Array.from(doc.querySelectorAll("button")).find(b => b.textContent === label);
    assert.ok(button, label);
    await act(async () => button.click());
  };
  const select = async () => act(async () => doc.querySelector<HTMLButtonElement>(".lp-grid button[aria-pressed]")!.click());
  await open("owner");
  assert.equal(doc.images.length,1);
  await select();
  await click("다이어트");
  await select();
  await click("이전 다이어트 사진 불러오기");
  assert.equal(doc.images.length,2);
  await click("전체");
  assert.equal(doc.images.length,3);
  assert.equal(doc.querySelectorAll(".lp-strip button").length,2);
  assert.ok(calls.some(x => x.includes("older=2026-12-23")));
  const thumbs = () => calls.filter(x => x.includes("thumb")).length;
  assert.equal(thumbs(),3);
  await act(async () => root.render(null));
  await open("owner");
  assert.equal(doc.images.length,1);
  assert.equal(thumbs(),3);
  await open("other");
  assert.equal(thumbs(),4);
  removed = true;
  await act(async () => root.render(null));
  await open("other");
  assert.equal(doc.images.length,0);
  assert.equal(calls.some(x => /view=image|\/image$/.test(x)),false);
});
