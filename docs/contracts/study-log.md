# STUDY LOG v1

`/study?tab=log` uses the canonical BLOG journal with the same shared-journal availability gate as MONEY. The pane reads through the existing `/api/log` endpoints and uses their account, profile and draft contracts. The public `demo=1` view does not mount the journal or query personal learning data.

The learning pane is account-scoped and read-only. `GET /api/study/statistics?from=YYYY-MM-DD&to=YYYY-MM-DD` retains the existing start-inclusive, end-exclusive Korean calendar range and returns exact day allocations in `daily[].effectiveSeconds`. This does not change the existing `month` query.

`GET /api/study/learning-sessions` accepts optional `includeTopics=true`. Each item then includes a top-level `topics: string[]` projected from the current effective summary. Omitted or false keeps the original item shape. Authenticated ownership, cursor ordering, completed/deleted filtering, and the meaning of `sliceSeconds` are unchanged. The browser reads individual detail only when opened.

The link into history uses `tab=history&historyDate=YYYY-MM-DD` to initialize both the calendar month and selected day. Workbook detail routes continue using `date` with their version and mode.
