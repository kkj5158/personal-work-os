import { validHistoryDate } from "./study/studyLog";
import { toDateKey } from "./date";
import { validLocalDate } from "./localDateBridge";
import { seoulToday } from "./seoulDate";

export type TabSystem = "WORK OS" | "NOTE SYS" | "LIFE CODE" | "DIET SYS" | "TRAINING SYS" | "Calendar" | "WORK FLOW" | "AUTHORING" | "CHECKLIST SYS" | "MONEY SYS" | "STUDY" | "BLOG" | "NAVER ARCHIVE";
export type GlobalTab = { tabId: string; system: TabSystem; route: string; title: string; contextKey: string; pinned: boolean };
export type TabState = { version: 1; tabs: GlobalTab[]; activeTabId: string | null };
export const TAB_STORAGE_KEY = "orbit.globalTabs.v1";
export const personalOsTitle = (page?: string) => page ? `${page} | Personal OS` : "Personal OS";
export const EMPTY_TABS: TabState = { version: 1, tabs: [], activeTabId: null };

const noteModules: Record<string, string> = { DAILY_HUB: "데일리 허브", DAILY_NOTES: "Daily Notes", ALL_NOTES: "모든 노트", RECENT_NOTES: "최근 노트", TAGS: "태그", CONNECTED_NOTES: "연결된 노트", GRAPH: "그래프", WORKSPACE_SETTINGS: "Workspace 설정", SYSTEM_SETTINGS: "NOTE SYS 설정", TRASH: "휴지통" };
// Only route context belongs in shell preferences. Unknown query parameters,
// credentials, content, selections and transient editor state are never stored.
const keys: Record<TabSystem, string[]> = {
  "NAVER ARCHIVE": [], BLOG: [], STUDY: ["tab", "demo", "date", "version", "part", "mode", "doc", "historyDate"],
  "WORK OS": ["date"], "NOTE SYS": ["workspace", "workspaceName", "note", "module", "date", "tag"],
  "LIFE CODE": ["date", "view", "kind", "period"], "DIET SYS": [], "TRAINING SYS": [], Calendar: ["date", "view", "mode", "tab", "timetable"], "WORK FLOW": ["date", "block", "note", "week", "view"], AUTHORING: [], "MONEY SYS": ["month", "category", "account"], "CHECKLIST SYS": ["identity", "area", "archived"],
};
/**
 * Every WORK FLOW screen the shell can open. GlobalTabs.navigate() drops any path missing here (no router.push),
 * so a WORK FLOW sidebar item whose route is not listed silently does nothing when clicked.
 */
export const WORKFLOW_PATHS = ["/workflow", "/workflow/projects", "/workflow/week", "/workflow/routine", "/workflow/today", "/workflow/todo", "/workflow/waiting", "/workflow/attention", "/workflow/timeline", "/workflow/shared-desk"];
export function tabTarget(href: string): Omit<GlobalTab, "tabId" | "pinned"> | null {
  if (!href.startsWith("/") || href.startsWith("//") || href.includes("\\")) return null;
  const url = new URL(href, "https://orbit.local");
  const path = url.pathname === "/training" ? "/training/log" : url.pathname;
  const authoring = path === "/authoring" || path === "/authoring/library" || /^\/authoring\/(quick-motivation|recovery|reality|grounded-future|past|review|sexual-pattern|responsibility|present-life|present-future-identity|earning-a-living|career-temperament|light-body-free-style|ren-daily-training|desired-physique)\/session\/[\da-f-]{36}(\/(full|report))?$/.test(path);
  const checklist = ["/checklist", "/checklist/progress", "/checklist/manage", "/checklist/manage/items", "/checklist/archived"].includes(path);
  const system: TabSystem | null  = path === "/training/log" ? "TRAINING SYS" : path === "/naver-archive" ? "NAVER ARCHIVE" : path === "/blog" ? "BLOG" : path === "/study" ? "STUDY" : /^\/money(?:\/(overview|transactions|bookkeeping|log|ledger|spending-calendar|income-calendar|coupang-work-calendar|workbench|analysis|loans|flow|review|classification|settings|reconciliation|accounts(?:\/[\da-f-]{36})?))?$/.test(path) ? "MONEY SYS" : checklist ? "CHECKLIST SYS" : authoring ? "AUTHORING" : WORKFLOW_PATHS.includes(path) ? "WORK FLOW" : ["/diet", "/diet/checklist", "/diet/record", "/diet/log", "/diet/planner", "/diet/note", "/diet/progress", "/diet/gallery", "/diet/identity"].includes(path) ? "DIET SYS" : path === "/notes" ? "NOTE SYS" : path === "/calendar" ? "Calendar" : ["/life/categories", "/life/calendar", "/life/sleep", "/life/sleep/records", "/life/sleep/statistics", "/life/sleep/settings"].includes(path) ? "LIFE CODE" : ["/worklog", "/worklog/log", "/worklog/checklist", "/worklog/attendance"].includes(path) ? "WORK OS" : null;
  if (!system) return null;
  const query = new URLSearchParams();
  const contextKeys = system === "DIET SYS" && path === "/diet/note" ? keys["NOTE SYS"] : system === "DIET SYS" && ["/diet/planner", "/diet/checklist", "/diet/record", "/diet/log"].includes(path) ? ["date"] : keys[system];
  for (const key of contextKeys) {
    let value = url.searchParams.get(key);
    if (path === "/worklog/log" && value !== null) {
      const today = toDateKey(seoulToday());
      if (!validLocalDate(value) || value > today) value = today;
    }
    if (system === "CHECKLIST SYS" && key === "archived" && value !== "1") continue;
    if (system === "Calendar" && key === "tab" && value !== "timetable" && value !== "sleep") continue;
    if (system === "Calendar" && key === "timetable" && !/^[\da-f]{8}-[\da-f]{4}-[\da-f]{4}-[\da-f]{4}-[\da-f]{12}$/i.test(value ?? "")) continue;
    if (system === "MONEY SYS" && key === "account" && !/^[\da-f]{8}-[\da-f]{4}-[\da-f]{4}-[\da-f]{4}-[\da-f]{12}$/i.test(value ?? "")) continue;
    if (system === "LIFE CODE") {
      if (!path.startsWith("/life/sleep") && path !== "/life/calendar") continue;
      if (key === "date" && (!/^\d{4}-\d{2}-\d{2}$/.test(value ?? "") || !Number.isFinite(Date.parse(value!)) || new Date(value!).toISOString().slice(0,10) !== value)) continue;
      if (key === "view" && !["calendar", "list", "day", "week", "month"].includes(value ?? "")) continue;
      if (key === "kind" && !["main", "nap"].includes(value ?? "")) continue;
      if (key === "period" && !["7d", "30d"].includes(value ?? "")) continue;
      if (!["/life/sleep", "/life/sleep/records", "/life/calendar"].includes(path) && key !== "period") continue;
      if (path !== "/life/sleep/statistics" && key === "period") continue;
    }
    if (system === "STUDY" && value && !((key === "tab" && ["today","workbooks","history","log","materials","coach"].includes(value)) || (key === "demo" && value === "1") || (key === "date" && /^\d{4}-\d{2}-\d{2}$/.test(value)) || (key === "version" && /^\d{1,5}$/.test(value)) || (key === "part" && ["required","extension"].includes(value)) || (key === "mode" && ["solve","handwritten","document"].includes(value)) || (key === "doc" && ["question","answer"].includes(value)) || (key === "historyDate" && query.get("tab") === "history" && !query.has("mode") && validHistoryDate(value)))) continue;
    if (value && value.length <= 240) query.set(key, value);
  }
  query.sort();
  const route = `${path}${query.size ? `?${query}` : ""}`;
  // A document has one logical identity even when opened from another module.
  const contextKey = system === "NOTE SYS" && query.has("note")
    ? `/notes?workspace=${query.get("workspace") ?? query.get("workspaceName") ?? ""}&note=${query.get("note")}` : system === "AUTHORING" ? path.replace(/\/(full|report)$/, "") : path === "/worklog/log" ? path : route;
  const title = system === "TRAINING SYS" ? "TRAINING SYS · 운동 LOG" : system === "NAVER ARCHIVE" ? "네이버 블로그" : system === "BLOG" ? "Blog · LOG" : system === "STUDY" ? (query.get("tab") === "log" ? "STUDY · 스터디 LOG" : "STUDY") : system === "MONEY SYS" ? `MONEY SYS · ${path.endsWith("spending-calendar")?"소비 달력":path.endsWith("income-calendar")?"수입 달력":path.endsWith("coupang-work-calendar")?"알바 근무 달력":path.endsWith("transactions")?"Transactions":path === "/money/log"?"가계부 LOG":path.endsWith("bookkeeping")?"가계부":path.endsWith("ledger")?"가계부":path.endsWith("workbench")?"AI 분류 작업대":path.endsWith("analysis")?"통계 / AI 분석":path.endsWith("loans")?"Loans":path.endsWith("reconciliation")?"잔액 점검":path.endsWith("flow")?"Overview":path.endsWith("review")?"Review Required":path.endsWith("classification")?"분류 · 규칙":path.endsWith("settings")?"Settings":path.includes("accounts")?"Accounts":"Overview"}` : system === "CHECKLIST SYS" ? `CHECKLIST SYS · ${{"/checklist":"Journal","/checklist/progress":"Progress","/checklist/manage":"Identity & Area","/checklist/manage/items":"Journal","/checklist/archived":"Journal"}[path]}` : system === "AUTHORING" ? (path === "/authoring/library" ? "AUTHORING · Library" : "AUTHORING") : system === "WORK FLOW" ? `WORK FLOW · ${{"/workflow":"Workpad","/workflow/today":"Workpad","/workflow/projects":"Projects","/workflow/timeline":"Timeline","/workflow/todo":"To-do","/workflow/week":"This Week","/workflow/routine":"Work Routine","/workflow/waiting":"Waiting","/workflow/attention":"WORK QUEUE","/workflow/shared-desk":"공유 작업대"}[path]}` : system === "DIET SYS" ? `DIET SYS · ${{"/diet":"홈","/diet/checklist":"체크리스트","/diet/record":"기록","/diet/planner":"플래너","/diet/note":"다이어트 노트","/diet/log":"다이어트 LOG","/diet/progress":"통계","/diet/gallery":"갤러리","/diet/identity":"정체성/목표"}[path]}` : system === "LIFE CODE" ? (path === "/life/categories" ? "LIFE OS · 카테고리" : path === "/life/calendar" ? "LIFE OS · 통합 캘린더" : `LIFE OS · 수면 ${({"/life/sleep":"Sleep","/life/sleep/records":"Sleep","/life/sleep/statistics":"통계","/life/sleep/settings":"설정"} as Record<string,string>)[path]}`) : system === "Calendar" ? `Calendar${query.get("date") ? ` · ${query.get("date")}` : ""}`
    : system === "NOTE SYS" ? (query.has("note") ? "NOTE SYS · 노트" : noteModules[query.get("module") ?? "DAILY_NOTES"] ?? "NOTE SYS")
    : path === "/worklog/log" ? "근무 LOG" : path.endsWith("/checklist") ? "체크리스트" : path.endsWith("/attendance") ? "출결 관리" : "근무 기록";
  return { system, route, title, contextKey };
}
export function visitTab(state: TabState, href: string, newTab = false, title?: string): TabState {
  const target = tabTarget(href);
  if (!target) return state;
  // A duplicate is a distinct tab. Route observation/refresh must keep the
  // currently selected copy rather than silently selecting its first sibling.
  const existing = state.tabs.find(tab => tab.tabId === state.activeTabId && tab.contextKey === target.contextKey)
    ?? state.tabs.find(tab => tab.contextKey === target.contextKey);
  if (existing) return { ...state, activeTabId: existing.tabId, tabs: state.tabs.map(tab => tab === existing ? { ...tab, ...target, title: title ?? tab.title } : tab) };
  const active = !newTab && state.tabs.find(tab => tab.tabId === state.activeTabId);
  const next = { ...target, title: title?.slice(0, 160) || target.title, tabId: active ? active.tabId : crypto.randomUUID(), pinned: active ? active.pinned : false };
  return { version: 1, tabs: active ? state.tabs.map(tab => tab === active ? next : tab) : [...state.tabs, next], activeTabId: next.tabId };
}
export function closeTab(state: TabState, tabId: string): TabState {
  const index = state.tabs.findIndex(tab => tab.tabId === tabId);
  if (index < 0) return state;
  const tabs = state.tabs.filter(tab => tab.tabId !== tabId);
  return { ...state, tabs, activeTabId: state.activeTabId === tabId ? tabs[Math.min(index, tabs.length - 1)]?.tabId ?? null : state.activeTabId };
}
export function selectTab(state: TabState, tabId: string): TabState {
  return state.tabs.some(tab => tab.tabId === tabId) ? { ...state, activeTabId: tabId } : state;
}
export function toggleTabPin(state: TabState, tabId: string): TabState {
  return { ...state, tabs: state.tabs.map(tab => tab.tabId === tabId ? { ...tab, pinned: !tab.pinned } : tab) };
}
export function duplicateTab(state: TabState, tabId: string): TabState {
  const index = state.tabs.findIndex(tab => tab.tabId === tabId);
  if (index < 0) return state;
  const duplicate = { ...state.tabs[index], tabId: crypto.randomUUID(), pinned: false };
  const tabs = [...state.tabs];
  tabs.splice(index + 1, 0, duplicate);
  return { ...state, tabs, activeTabId: duplicate.tabId };
}
export function closeOtherTabs(state: TabState, tabId: string): TabState {
  if (!state.tabs.some(tab => tab.tabId === tabId)) return state;
  const tabs = state.tabs.filter(tab => tab.tabId === tabId || tab.pinned);
  return { ...state, tabs, activeTabId: tabs.some(tab => tab.tabId === state.activeTabId) ? state.activeTabId : tabId };
}
export function closeTabsToRight(state: TabState, tabId: string): TabState {
  const index = state.tabs.findIndex(tab => tab.tabId === tabId);
  if (index < 0) return state;
  const tabs = state.tabs.filter((tab, position) => position <= index || tab.pinned);
  return { ...state, tabs, activeTabId: tabs.some(tab => tab.tabId === state.activeTabId) ? state.activeTabId : tabId };
}
export function reorderTabs(state: TabState, from: string, to: string): TabState {
  const source = state.tabs.findIndex(tab => tab.tabId === from), destination = state.tabs.findIndex(tab => tab.tabId === to);
  if (source < 0 || destination < 0 || source === destination) return state;
  const tabs = [...state.tabs]; const [tab] = tabs.splice(source, 1); tabs.splice(destination, 0, tab);
  return { ...state, tabs };
}
export function restoreTabs(raw: string | null): TabState {
  try {
    const parsed = JSON.parse(raw ?? "null");
    if (parsed?.version !== 1 || !Array.isArray(parsed.tabs)) return EMPTY_TABS;
    const tabs: GlobalTab[] = [];
    for (const row of parsed.tabs.slice(0, 100)) {
      const target = typeof row?.route === "string" ? tabTarget(row.route) : null;
      const tabId = typeof row?.tabId === "string" ? row.tabId.slice(0, 100) : "";
      if (!target || !tabId || tabs.some(tab => tab.tabId === tabId)) continue;
      const title = (target.title === "WORK FLOW · Workpad" && row.title === "WORK FLOW · Today") || (target.system === "LIFE CODE" && ["LIFE CODE · 카테고리", "LIFE · 카테고리"].includes(row.title))
        ? target.title : typeof row.title === "string" ? row.title.slice(0, 160) : target.title;
      tabs.push({ ...target, tabId, title, pinned: row.pinned === true });
    }
    return { version: 1, tabs, activeTabId: tabs.find(tab => tab.tabId === parsed.activeTabId)?.tabId ?? tabs[0]?.tabId ?? null };
  } catch { return EMPTY_TABS; }
}
