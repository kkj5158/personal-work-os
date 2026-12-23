import assert from "node:assert/strict";
import test from "node:test";
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { JSDOM } from "jsdom";
import { AppRouterContext } from "next/dist/shared/lib/app-router-context.shared-runtime";
import { PathnameContext } from "next/dist/shared/lib/hooks-client-context.shared-runtime";
import { Sidebar } from "../../../components/Sidebar";

test("TRAINING has a single sidebar, the embedded journal and a text-only placeholder", async () => {
  Object.assign(globalThis, { React });
  // The node test runner does not bundle the real LogApp stylesheet.
  require.extensions[".css"] = () => {};
  const { TrainingLog } = await import("./TrainingLog");
  const router = {} as React.ContextType<typeof AppRouterContext>;
  const html = renderToStaticMarkup(
    <AppRouterContext.Provider value={router}>
      <PathnameContext.Provider value="/training/log">
        <Sidebar /><TrainingLog />
      </PathnameContext.Provider>
    </AppRouterContext.Provider>,
  );
  const dom = new JSDOM(html);
  const doc = dom.window.document;
  assert.equal(doc.querySelectorAll(".app-sidebar").length, 1);
  assert.equal(doc.querySelector("h1")?.textContent, "운동 LOG");
  assert.equal(doc.querySelectorAll('nav[aria-label="TRAINING SYS 메뉴"] button').length, 1);
  assert.ok(doc.querySelector('button[aria-current="page"] .lucide-notebook-pen'));
  assert.ok(doc.querySelector(".training-feed .pos-log-embedded"));
  const panel = doc.querySelector(".training-placeholder")!;
  assert.equal(panel.childElementCount, 0);
  assert.equal(panel.textContent, "업데이트 예정");
  dom.window.close();
});
