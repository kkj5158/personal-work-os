import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { test } from "node:test";
import React, { act } from "react";
import { createRoot } from "react-dom/client";
import { JSDOM } from "jsdom";
import { AppRouterContext } from "next/dist/shared/lib/app-router-context.shared-runtime";
import { SearchParamsContext } from "next/dist/shared/lib/hooks-client-context.shared-runtime";
import { apiClient, ApiError } from "@/lib/api/client";
import type { CalendarRangeResponse } from "@/lib/api/types";
import { PREFERENCE_KEY } from "./appearance";

const require = createRequire(import.meta.url);
require.extensions[".css"] = () => {};

test("day and week ignore range State and legacy visibility, while the former strip opens a normal draft", async t => {
  const { default: CalendarPage } = await import("./page");
  const date = "2026-09-09";
  const dom = new JSDOM('<div id="root"></div>', { url: "https://orbit.local/calendar" });
  const { document } = dom.window;
  Object.assign(globalThis, {
    React, window: dom.window, document, localStorage: dom.window.localStorage,
    HTMLElement: dom.window.HTMLElement, HTMLInputElement: dom.window.HTMLInputElement,
    Element: dom.window.Element, Node: dom.window.Node, IS_REACT_ACT_ENVIRONMENT: true,
    requestAnimationFrame: () => 1, cancelAnimationFrame: () => {},
  });
  Object.assign(dom.window.HTMLElement.prototype, {
    setPointerCapture() {}, attachEvent() {}, detachEvent() {},
  });
  const range: CalendarRangeResponse = {
    planBlocks: [{
      id: "plan", title: "Ordinary plan", domainType: "WORK",
      startAt: date + "T09:00:00", endAt: date + "T10:00:00",
      activityCategoryId: null, lifeCategoryId: null, phaseId: null, memo: null,
    }],
    actualBlocks: [], unscheduledActual: [], attendanceContext: [], workRecords: [],
    stateBlocks: [{
      id: "stable", date, stateGroup: "STABLE", label: "Legacy State fixture",
      startAt: date + "T08:00:00", endAt: date + "T09:00:00", memo: null,
    }],
  };
  const group = {
    id: "group", title: "Ordinary group", timeRule: "SAME_TIME_EACH_DAY", color: "#64748b",
    startDate: date, endDate: date, startTime: "13:00", endTime: "14:00", weekdays: [3], days: [],
  };
  let stateBlocks = range.stateBlocks;
  t.mock.method(apiClient, "get", async (path: string) => {
    if (path.startsWith("/api/calendar?")) return { ...range, stateBlocks };
    if (path.startsWith("/api/calendar/visual-groups?")) return [group];
    if (path === "/api/activity-categories" || path === "/api/life-categories") return [];
    throw new ApiError(404, "No fixture for this surface");
  });
  t.mock.method(apiClient, "scoped", async () => { throw new ApiError(404, "No reflection"); });
  const mutations: string[] = [];
  for (const method of ["post", "put", "patch", "delete"] as const) {
    t.mock.method(apiClient, method, async (path: string) => { mutations.push(path); });
  }
  const router = { bfcacheId: "calendar-test", back() {}, forward() {}, refresh() {}, push() {}, replace() {}, prefetch() {} };
  const root = createRoot(document.getElementById("root")!);
  try {
    for (const view of ["day", "week"]) {
      for (const legacy of [true, false, undefined]) {
        for (const rows of [range.stateBlocks, []]) {
          stateBlocks = rows;
          localStorage.setItem(PREFERENCE_KEY, JSON.stringify({ stateVisible: legacy, groupVisibility: { all: true } }));
          const params = new URLSearchParams({ date, view, mode: "all" });
          await act(async () => root.render(
            <AppRouterContext.Provider value={router}>
              <SearchParamsContext.Provider value={params}>
                <CalendarPage key={view + String(legacy) + rows.length} />
              </SearchParamsContext.Provider>
            </AppRouterContext.Provider>,
          ));
          assert.equal(document.querySelectorAll("[data-calendar-date]").length, view === "day" ? 1 : 7);
          assert.equal(document.querySelector("[data-state-rail], [aria-label^='상태 ']"), null);
          assert.doesNotMatch(document.querySelector(".cal-context")!.textContent!, /State/);
          assert.match(document.querySelector(".cal-context")!.textContent!, /그룹 블록/);
          assert.ok(document.querySelector("[data-calendar-block='plan']"));
          assert.ok(document.querySelector("[data-visual-group='group']"));
        }
      }
    }

    const column = document.querySelector<HTMLElement>("[data-calendar-date='2026-09-09']")!;
    column.getBoundingClientRect = () => new dom.window.DOMRect(232, 0, 92, 1440);
    column.parentElement!.getBoundingClientRect = () => new dom.window.DOMRect(0, 0, 692, 1440);
    for (const type of ["pointerdown", "pointerup"]) {
      await act(async () => column.dispatchEvent(new dom.window.MouseEvent(type, {
        bubbles: true, button: 0, clientX: 235, clientY: 480,
      })));
    }
    const editor = document.querySelector(".calendar-editor")!;
    assert.match(editor.querySelector("header")!.textContent!, /Plan/);
    assert.ok(editor.querySelector("[aria-label='블록 상태']"));
    assert.equal(editor.querySelector("[aria-label='한줄 설명']"), null);
    assert.equal(editor.querySelector<HTMLInputElement>("input[type=time]")!.value, "08:00");
    assert.deepEqual(mutations, []);
  } finally {
    await act(async () => root.unmount());
    dom.window.close();
  }
});
