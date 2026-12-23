import assert from "node:assert/strict";
import { test } from "node:test";
import { closeTab, closeOtherTabs, closeTabsToRight, duplicateTab, selectTab, toggleTabPin, EMPTY_TABS, personalOsTitle, reorderTabs, restoreTabs, TAB_STORAGE_KEY, tabTarget, visitTab } from "./globalTabs";

test("STUDY menu routes restore in both personal and sample modes", () => {
  const menus = ["today", "workbooks", "history", "log", "materials", "coach"];
  const routes = menus.flatMap(tab => [`/study?tab=${tab}`, `/study?demo=1&tab=${tab}`]);
  const state = routes.reduce((tabs, route) => visitTab(tabs, route, true), EMPTY_TABS);
  assert.deepEqual(restoreTabs(JSON.stringify(state)), state);
  assert.deepEqual(state.tabs.map(tab => tab.route), routes);
  assert.ok(state.tabs.every(tab => tab.system === "STUDY"));
  assert.equal(tabTarget("/study?tab=unknown")?.route, "/study");
  assert.equal(tabTarget("/study?demo=1&tab=log")?.title, "STUDY · 스터디 LOG");
});

test("learning history preserves a validated day without using the solve date", () => {
  const route = "/study?historyDate=2026-12-22&tab=history";
  const state = visitTab(EMPTY_TABS, "/study?tab=history&historyDate=2026-12-22");
  assert.equal(restoreTabs(JSON.stringify(state)).tabs[0].route, route);
  assert.equal(tabTarget("/study?tab=history&historyDate=2026-02-30")?.route, "/study?tab=history");
  assert.equal(tabTarget("/study?tab=log&historyDate=2026-12-22")?.route, "/study?tab=log");
  assert.equal(tabTarget("/study?tab=history&date=2026-12-21&mode=solve&historyDate=2026-12-22")?.route,
    "/study?date=2026-12-21&mode=solve&tab=history");
});

test("opening sample materials leaves the original study tab and detail context available", () => {
  const history = visitTab(EMPTY_TABS, "/study?tab=history&demo=1");
  const materials = visitTab(history, "/study?tab=materials&demo=1", true);
  const detail = visitTab(materials, "/study?tab=workbooks&demo=1&date=2026-12-23&version=2&part=required&mode=document&doc=answer");
  const restored = restoreTabs(JSON.stringify(detail));
  assert.equal(restored.tabs[0].route, "/study?demo=1&tab=history");
  assert.equal(restored.tabs[1].route, "/study?date=2026-12-23&demo=1&doc=answer&mode=document&part=required&tab=workbooks&version=2");
  assert.equal(visitTab(restored, "/study?tab=workbooks&demo=1").tabs[1].route, "/study?demo=1&tab=workbooks");
});

test("Calendar timetable deep links survive shell restoration without storing document content",()=>{
  const id="10000000-0000-4000-8000-000000000001";
  const state=visitTab(EMPTY_TABS,`/calendar?tab=timetable&timetable=${id}&view=week&mode=plan&content=private`);
  assert.equal(restoreTabs(JSON.stringify(state)).tabs[0].route,`/calendar?mode=plan&tab=timetable&timetable=${id}&view=week`);
  assert.equal(tabTarget("/calendar?tab=unknown&timetable=invalid")?.route,"/calendar");
});

test("Calendar month and exact weekly-review context restore without diary content",()=>{
  for(const view of ["month","week"]){const state=visitTab(EMPTY_TABS,`/calendar?date=2026-09-28&view=${view}&mode=review&memo=private`);assert.equal(restoreTabs(JSON.stringify(state)).tabs[0].route,`/calendar?date=2026-09-28&mode=review&view=${view}`);}
});

test("MONEY calendars and LOG navigate and restore as independent titled routes", () => {
  for (const [route, title] of [["log", "가계부 LOG"], ["spending-calendar", "소비 달력"], ["income-calendar", "수입 달력"], ["coupang-work-calendar", "알바 근무 달력"]]) {
    assert.equal(tabTarget("/money/" + route)?.system, "MONEY SYS");
    assert.equal(tabTarget("/money/" + route)?.title, "MONEY SYS · " + title);
    const tabs = visitTab(EMPTY_TABS, "/money/" + route, true);
    assert.equal(restoreTabs(JSON.stringify(tabs)).tabs[0].route, "/money/" + route);
  }
});

test('WORK FLOW routes preserve daily source context in shared tabs',()=>{
 const target=tabTarget('/workflow/today?date=2026-09-14&block=source&content=private');
 assert.equal(target?.system,'WORK FLOW');assert.equal(target?.route,'/workflow/today?block=source&date=2026-09-14');
 for(const route of ['projects','week','routine','today','todo','waiting','timeline'])assert.equal(tabTarget(`/workflow/${route}`)?.system,'WORK FLOW');
 // This Week keeps its week/view context (Timeline "주간 ↗" opens a specific week's board).
 assert.equal(tabTarget('/workflow/week?view=board&week=2026-09-28&secret=x')?.route,'/workflow/week?view=board&week=2026-09-28');
 assert.equal(tabTarget('/workflow/week')?.title,'WORK FLOW · This Week');assert.equal(tabTarget('/workflow/waiting')?.title,'WORK FLOW · Waiting');
 assert.equal(tabTarget('/workflow/calendar'),null);
});

test('Shared Desk opens in the existing WORK FLOW shell and restores its Korean title',()=>{
 const target=tabTarget('/workflow/shared-desk?body=private&token=private');
 assert.equal(target?.system,'WORK FLOW');assert.equal(target?.route,'/workflow/shared-desk');
 assert.equal(target?.title,'WORK FLOW · 공유 작업대');
 assert.equal(restoreTabs(JSON.stringify(visitTab(EMPTY_TABS,'/workflow/shared-desk'))).tabs[0].title,'WORK FLOW · 공유 작업대');
});

test("Personal OS naming preserves the existing tab compatibility key", () => {
  assert.equal(personalOsTitle("Calendar"), "Calendar | Personal OS");
  assert.equal(personalOsTitle(), "Personal OS");
  assert.equal(TAB_STORAGE_KEY, "orbit.globalTabs.v1");
});

test("DIET Note retains canonical note/workspace/date context inside the DIET shell", () => {
  const target = tabTarget("/diet/note?workspace=diet&note=canonical&date=2026-10-14&module=ALL_NOTES&content=private&token=secret");
  assert.equal(target?.system, "DIET SYS");
  assert.equal(target?.route, "/diet/note?date=2026-10-14&module=ALL_NOTES&note=canonical&workspace=diet");
  assert.equal(target?.title, "DIET SYS · 다이어트 노트");
  assert.equal(tabTarget("/diet/planner?date=2026-10-14&content=private")?.route, "/diet/planner?date=2026-10-14");
});

test("saved Today feature tabs restore as Workpad and retain canonical note context", () => {
  const saved = visitTab(EMPTY_TABS, "/workflow/today?note=source-note", true, "WORK FLOW · Today");
  const restored = restoreTabs(JSON.stringify(saved));
  assert.equal(restored.tabs[0].title, "WORK FLOW · Workpad");
  assert.equal(restored.tabs[0].route, "/workflow/today?note=source-note");
  assert.equal(duplicateTab(restored, restored.tabs[0].tabId).tabs[1].route, restored.tabs[0].route);
  assert.equal(restored.activeTabId, saved.activeTabId);
});

test("cross-system targets preserve workspace and calendar context without content", () => {
  const routes = ["/worklog?date=2026-09-11", "/notes?workspace=one&note=design", "/life/categories", "/calendar?date=2026-09-11&view=week&mode=compare"];
  const state = routes.reduce((state, route) => visitTab(state, route, true), EMPTY_TABS);
  assert.deepEqual(state.tabs.map(tab => tab.system), ["WORK OS", "NOTE SYS", "LIFE CODE", "Calendar"]);
  assert.equal(state.tabs[3].route, "/calendar?date=2026-09-11&mode=compare&view=week");
  assert.equal(tabTarget("/notes?workspace=one&note=design&context=excerpt&content=secret&token=secret")?.route, "/notes?note=design&workspace=one");
  assert.equal(tabTarget("//evil.test/notes"), null);
  assert.equal(tabTarget("/\\evil.test/notes"), null);
  assert.equal(tabTarget("/login"), null);
});
test("normal navigation replaces active context while explicit new tabs dedupe logical notes", () => {
  let state = visitTab(EMPTY_TABS, "/worklog");
  const firstId = state.activeTabId;
  state = visitTab(state, "/worklog/checklist");
  assert.equal(state.tabs.length, 1); assert.equal(state.activeTabId, firstId);
  state = visitTab(state, "/notes?workspace=one&note=design", true, "설계");
  const noteId = state.activeTabId;
  state = visitTab(state, "/notes?module=RECENT_NOTES&workspace=one&note=design", true);
  assert.equal(state.tabs.length, 2); assert.equal(state.activeTabId, noteId); assert.equal(state.tabs[1].title, "설계");
  state = visitTab(state, "/notes?workspace=two&note=design", true);
  assert.equal(state.tabs.length, 3);
});
test("close picks a neighbour, reorder and refresh preserve active identity", () => {
  const state = ["/worklog", "/notes", "/calendar"].reduce((state, route) => visitTab(state, route, true), EMPTY_TABS);
  const reordered = reorderTabs(state, state.tabs[2].tabId, state.tabs[0].tabId);
  assert.equal(reordered.tabs[0].system, "Calendar");
  assert.equal(reordered.activeTabId, state.activeTabId);
  assert.deepEqual(restoreTabs(JSON.stringify(reordered)), reordered);
  const closed = closeTab(reordered, reordered.activeTabId!);
  assert.equal(closed.tabs.length, 2); assert.equal(closed.activeTabId, closed.tabs[0].tabId);
  assert.deepEqual(closeTab(closeTab(closed, closed.tabs[0].tabId), closed.tabs[1].tabId), EMPTY_TABS);
});
test("corrupt storage and unsafe saved targets cannot become navigation", () => {
  assert.deepEqual(restoreTabs("broken"), EMPTY_TABS);
  assert.deepEqual(restoreTabs('{"version":2,"tabs":[]}'), EMPTY_TABS);
  const state = restoreTabs(JSON.stringify({ version: 1, activeTabId: "evil", tabs: [
    { tabId: "evil", route: "https://evil.test", title: "bad" },
    { tabId: "one", route: "/worklog", title: "good", content: "never restore content" },
    { tabId: "one", route: "/worklog", title: "duplicate identity" },
  ] }));
  assert.equal(state.tabs.length, 1); assert.equal(state.activeTabId, "one");
  assert.equal("content" in state.tabs[0], false);
});

test("pinned tabs retain order and survive bulk close, direct close stays explicit", () => {
  let state = ["/worklog", "/notes", "/calendar", "/authoring"].reduce((value, route) => visitTab(value, route, true), EMPTY_TABS);
  const [work, note, calendar, authoring] = state.tabs;
  state = toggleTabPin(state, calendar.tabId);
  assert.deepEqual(state.tabs.map(tab => tab.tabId), [work, note, calendar, authoring].map(tab => tab.tabId));
  assert.deepEqual(restoreTabs(JSON.stringify(state)), state);
  const others = closeOtherTabs(state, note.tabId);
  assert.deepEqual(others.tabs.map(tab => tab.tabId), [note.tabId, calendar.tabId]);
  assert.equal(others.activeTabId, note.tabId);
  const right = closeTabsToRight(state, work.tabId);
  assert.deepEqual(right.tabs.map(tab => tab.tabId), [work.tabId, calendar.tabId]);
  assert.equal(right.activeTabId, work.tabId);
  const pinnedActive = selectTab(state, calendar.tabId);
  assert.equal(closeOtherTabs(pinnedActive, note.tabId).activeTabId, calendar.tabId);
  assert.equal(closeTabsToRight(pinnedActive, work.tabId).activeTabId, calendar.tabId);
  assert.equal(closeTab(pinnedActive, calendar.tabId).tabs.some(tab => tab.pinned), false);
  assert.equal(toggleTabPin(state, calendar.tabId).tabs[2].pinned, false);
  assert.equal(restoreTabs(JSON.stringify({ ...state, tabs: [{ ...work, pinned: "true" }] })).tabs[0].pinned, false);
});

test("duplicates keep route context, independent identity, selection and restoration", () => {
  const original = visitTab(EMPTY_TABS, "/notes?workspace=one&note=design", true, "설계");
  const pinned = toggleTabPin(original, original.activeTabId!);
  const state = duplicateTab(pinned, pinned.activeTabId!);
  const [first, copy] = state.tabs;
  assert.notEqual(copy.tabId, first.tabId);
  assert.equal(copy.contextKey, first.contextKey); assert.equal(copy.route, first.route); assert.equal(copy.title, first.title);
  assert.equal(first.pinned, true); assert.equal(copy.pinned, false);
  assert.equal(state.activeTabId, copy.tabId);
  assert.deepEqual(restoreTabs(JSON.stringify(state)), state);
  assert.equal(visitTab(state, copy.route).activeTabId, copy.tabId);
  assert.equal(visitTab(selectTab(state, first.tabId), copy.route).activeTabId, first.tabId);
  const navigated = visitTab(state, "/calendar");
  assert.equal(navigated.tabs[0].route, first.route);
  assert.equal(navigated.tabs[1].tabId, copy.tabId); assert.equal(navigated.tabs[1].route, "/calendar");
  assert.equal(visitTab(pinned, "/calendar").tabs[0].pinned, true);
});

test('Work Routine restores its own deep link and title',()=>{
 const target=tabTarget('/workflow/routine?content=private');assert.equal(target?.route,'/workflow/routine');assert.equal(target?.title,'WORK FLOW · Work Routine');
 assert.equal(restoreTabs(JSON.stringify(visitTab(EMPTY_TABS,'/workflow/routine'))).tabs[0].route,'/workflow/routine');
});

test("TRAINING shares one canonical tab across direct links, re-entry and session restore", () => {
  const initial = visitTab(EMPTY_TABS, "/diet/log");
  const opened = visitTab(initial, "/training?date=2026-12-24&token=omit", true);
  assert.deepEqual(tabTarget("/training/log"), {
    system: "TRAINING SYS", title: "TRAINING SYS · 운동 LOG", route: "/training/log", contextKey: "/training/log",
  });
  assert.equal(tabTarget("/training/planner"), null);
  assert.equal(opened.tabs.length, 2);
  assert.equal(opened.tabs[1].route, "/training/log");
  const restored = restoreTabs(JSON.stringify(opened));
  assert.deepEqual(visitTab(selectTab(restored, initial.activeTabId!), "/training/log", true), opened);
});
