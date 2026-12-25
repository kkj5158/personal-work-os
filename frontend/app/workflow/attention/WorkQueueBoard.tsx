
"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { apiClient, ApiError } from "@/lib/api/client";
import { useWorkflow } from "../WorkflowContext";
import { WorkQueueDetail, Options, ProjectSelect, Progress } from "./WorkQueueDetail";
import {
  actors, dateLabel, filtersInitial, needsAttention, ordered, projectLabel, queuePath, sortCards, stages, statuses,
  type Card, type Detail, type QueueStatus, type Status, type Write,
} from "./queueModel";
import css from "./workQueue.module.css";

function message(error: unknown) {
  if (error instanceof ApiError) {
    if (error.status === 409) return "업무 상태나 버전이 변경됐습니다. 최신 내용을 확인해 주세요.";
    if (error.status === 503) return "업무 원본과 연결되지 않았습니다. 잠시 후 다시 시도해 주세요.";
    if (error.status === 404) return "요청한 업무를 찾을 수 없습니다.";
    if (error.status === 400) return "입력 내용과 업무 ID를 확인해 주세요.";
  }
  return "응답을 확인하지 못했습니다. 같은 요청으로 다시 시도할 수 있습니다.";
}

export default function WorkQueueBoard() {
  const { projects } = useWorkflow();
  const [status, setStatus] = useState<QueueStatus>();
  const [checkedAt, setCheckedAt] = useState(0);
  const [cards, setCards] = useState<Card[]>();
  const [view, setView] = useState("BOARD");
  const [all, setAll] = useState(false);
  const [filters, setFilters] = useState(filtersInitial);
  const [sort, setSort] = useState("recent");
  const [selected, setSelected] = useState("");
  const [detail, setDetail] = useState<Detail>();
  const [draft, setDraft] = useState<Status>();
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const [retry, setRetry] = useState<Write>();
  const [dragging, setDragging] = useState<Card>();
  const [transition, setTransition] = useState<{ card: Card; value: Status }>();
  const reading = useRef(false);
  const saving = useRef(false);
  const detailRequest = useRef(0);

  const refresh = useCallback(async () => {
    if (reading.current) return;
    reading.current = true;
    try {
      const snapshot = await apiClient.get<QueueStatus>(queuePath + "/status");
      setStatus(snapshot);
      setCheckedAt(Date.now());
      setCards(snapshot.online ? await apiClient.post<Card[]>(queuePath + "/relay", { operation: "BOARD" }) : undefined);
      setError(previous => previous === "작업큐에 연결하지 못했습니다." ? "" : previous);
    } catch {
      setCards(undefined);
      setError("작업큐에 연결하지 못했습니다.");
    } finally { reading.current = false; }
  }, []);

  const show = useCallback(async (goal: string) => {
    const version = ++detailRequest.current;
    try {
      const next = await apiClient.post<Detail>(queuePath + "/relay", { operation: "DETAIL", goalId: goal });
      if (version === detailRequest.current) setDetail(next);
    } catch (failure) {
      if (version !== detailRequest.current) return;
      if (failure instanceof ApiError && failure.status === 404) setDetail(undefined);
      setError(message(failure));
    }
  }, []);

  useEffect(() => {
    const initial = window.setTimeout(() => {
      setSelected(new URLSearchParams(location.search).get("goal") ?? "");
      void refresh();
    }, 0);
    const wake = () => { if (!document.hidden) void refresh(); };
    const timer = window.setInterval(wake, 5000);
    window.addEventListener("focus", wake);
    document.addEventListener("visibilitychange", wake);
    return () => {
      clearTimeout(initial); clearInterval(timer);
      window.removeEventListener("focus", wake);
      document.removeEventListener("visibilitychange", wake);
    };
  }, [refresh]);

  const online = status?.online === true && cards !== undefined;
  const revision = cards?.find(card => card.goalId === selected)?.revision;
  useEffect(() => {
    if (selected && online) {
      const timer = window.setTimeout(() => { void show(selected); }, 0);
      return () => clearTimeout(timer);
    }
  }, [selected, revision, online, show]);

  async function copy(value: string) {
    try { await navigator.clipboard.writeText(value); setNotice("복사했습니다."); }
    catch { setError("클립보드에 접근할 수 없습니다."); }
  }

  async function submit(command: Write) {
    if (saving.current) return false;
    saving.current = true;
    setBusy(true); setError(""); setRetry(undefined);
    try {
      const result = await apiClient.post<{ status?: string; displayId?: string }>(queuePath + "/" + command.route, command.body);
      if (command.route === "events") {
        setNotice(result.status === "REJECTED" ? "접수가 반려되었습니다." : `${result.displayId} · 접수 완료 · 처리 대기`);
        setDraft(undefined);
      } else {
        setNotice("저장했습니다.");
        if (command.body.operation === "DELETE") { setSelected(""); setDetail(undefined); }
        else if (selected === command.body.goalId) await show(selected);
      }
      await refresh();
      return true;
    } catch (failure) {
      setError(message(failure));
      if (!(failure instanceof ApiError) || failure.status >= 500) setRetry(command);
      if (failure instanceof ApiError && failure.status === 409 && selected) void show(selected);
      return false;
    } finally { setBusy(false); saving.current = false; }
  }

  function mutate(card: Card, operation: string, args: Record<string, unknown> = {}) {
    return submit({ route: "relay", body: { requestId: crypto.randomUUID(), goalId: card.goalId,
      expectedRevision: card.revision, operation, ...args } });
  }

  function move(card: Card, value: Status) {
    if (card.status === value || !online || busy || retry) return;
    if (["DONE", "QUESTION", "APPROVAL", "ERROR"].includes(value)) {
      setTransition({ card, value });
      return;
    }
    void mutate(card, "STATUS", { value });
  }

  function filter<K extends keyof typeof filtersInitial>(key: K, value: typeof filtersInitial[K]) {
    setFilters(previous => ({ ...previous, [key]: value }));
  }

  const query = filters.search.trim().toLowerCase();
  const visible = sortCards((cards ?? []).filter(card => {
    if ((view === "TRASH") !== (card.availability === "TRASH")) return false;
    if (view !== "TRASH" && !all && ["DONE", "HOLD"].includes(card.status) && !filters.status) return false;
    return (!query || [card.title, card.fact, card.description, card.displayId, projectLabel(projects, card.projectId)]
      .some(text => text?.toLowerCase().includes(query))) &&
      (!filters.project || (card.projectId ?? "NONE") === filters.project) &&
      (!filters.status || card.status === filters.status) &&
      (!filters.stage || card.stage === filters.stage) &&
      (!filters.actor || card.actor === filters.actor) &&
      (!filters.attention || needsAttention.has(card.status)) &&
      (!filters.days || Date.parse(card.updatedAt) >= checkedAt - Number(filters.days) * 86400000);
  }), sort);
  const lanes = filters.status ? [filters.status as Status] : all ? ordered : ordered.slice(0, 6);

  function reorderPin(card: Card, destination: Card) {
    const siblings = visible.filter(item => item.pinned && item.status === card.status && item.goalId !== card.goalId);
    const previous = siblings[siblings.findIndex(item => item.goalId === destination.goalId) - 1];
    const order = ((previous?.pinOrder ?? destination.pinOrder - 2000) + destination.pinOrder) / 2;
    void mutate(card, "PIN", { value: true, order });
  }

  const tile = (card: Card) => <article key={card.goalId} className={css.tile}
    data-status={card.status} data-selected={selected === card.goalId}
    draggable={online && !busy && !retry && view === "BOARD"}
    onDragStart={event => { setDragging(card); event.dataTransfer.effectAllowed = "move"; event.dataTransfer.setData("text/plain", card.goalId); }}
    onDragEnd={() => setDragging(undefined)}
    onDragOver={event => { if (dragging?.pinned && card.pinned && dragging.status === card.status) event.preventDefault(); }}
    onDrop={event => {
      if (!dragging?.pinned || !card.pinned || dragging.status !== card.status || dragging.goalId === card.goalId) return;
      event.preventDefault(); event.stopPropagation();
      reorderPin(dragging, card);
      setDragging(undefined);
    }}>
    <div className={css.meta}><span>{projectLabel(projects, card.projectId)}</span>
      {card.pinned && <span className={css.pin} aria-label="고정됨">◆</span>}</div>
    <button className={css.cardTitle} onClick={() => setSelected(card.goalId)}>{card.title}</button>
    <p>{card.fact ?? card.description}</p>
    <div className={css.meta}><span>{actors[card.actor]} · {stages[card.stage]}</span>
      <time dateTime={card.updatedAt}>{dateLabel(card.updatedAt)}</time></div>
    <Progress card={card} />
    <div className={css.cardFooter}>
      <button className={css.copy} aria-label={card.displayId + " 복사"} onClick={() => void copy(card.displayId)}>{card.displayId} ⧉</button>
      {view !== "BOARD" && <span className={css.statusChip}>{statuses[card.status]}</span>}
    </div>
  </article>;

  return <main className={css.root}>
    <header className={css.header}><div><h1>작업 큐</h1>
      <p className={css.connection} data-online={online}>{online ? (status?.hosted ? "TEAM KAFKA 연결됨" : "데스크톱 연결됨")
        : error ? "업무 목록을 불러오지 못했습니다."
          : status?.online ? "업무 목록 확인 중"
            : status ? (status.hosted ? "TEAM KAFKA 연결 대기" : "데스크톱 연결 대기") : "연결 상태 확인 중"}</p></div>
      <div className={css.actions}><a href="/workflow/attention?legacy=1">기존 큐 보기</a><button className={css.primary} onClick={() => setDraft("ACTIVE")}>+ 작업 추가</button></div></header>
    <div className={css.toolbar}>
      <nav aria-label="작업 큐 보기">{[["BOARD", "보드"], ["STACK", "스택"], ["GROUP", "그룹"], ["TRASH", "휴지통"]].map(([key, label]) =>
        <button key={key} aria-pressed={view === key} onClick={() => setView(key)}>{label}</button>)}</nav>
      <button aria-pressed={filters.attention} onClick={() => filter("attention", !filters.attention)}>
        확인 필요{online && <span className={css.badge}>{cards?.filter(card => card.availability === "ACTIVE" && needsAttention.has(card.status)).length}</span>}
      </button>
      <label><input type="checkbox" checked={all} onChange={event => setAll(event.target.checked)} /> 완료·보류 표시</label>
      <input aria-label="작업 검색" placeholder="작업명, ID, 내용 검색" value={filters.search} onChange={event => filter("search", event.target.value)} />
    </div>
    <div className={css.filters}>
      <select aria-label="프로젝트 필터" value={filters.project} onChange={event => filter("project", event.target.value)}>
        <option value="">전체 프로젝트</option><option value="NONE">프로젝트 없음</option>
        {projects.map(project => <option key={project.id} value={project.id}>{project.title}</option>)}</select>
      <select aria-label="상태 필터" value={filters.status} onChange={event => filter("status", event.target.value)}>
        <option value="">전체 상태</option><Options values={statuses} /></select>
      <select aria-label="실행 주체 필터" value={filters.actor} onChange={event => filter("actor", event.target.value)}>
        <option value="">전체 주체</option><Options values={actors} /></select>
      <select aria-label="단계 필터" value={filters.stage} onChange={event => filter("stage", event.target.value)}>
        <option value="">전체 단계</option><Options values={stages} /></select>
      <select aria-label="기간 필터" value={filters.days} onChange={event => filter("days", event.target.value)}>
        <option value="">전체 기간</option><option value="7">최근 7일</option><option value="30">최근 30일</option><option value="90">최근 90일</option></select>
      <select aria-label="정렬" value={sort} onChange={event => setSort(event.target.value)}>
        <option value="recent">최근 갱신순</option><option value="created">최근 생성순</option><option value="oldest">오래된 순</option>
        <option value="low">낮은 진행률순</option><option value="high">높은 진행률순</option><option value="attention">개입 우선순</option></select>
      <button onClick={() => { setFilters(filtersInitial); setSort("recent"); }}>초기화</button>
    </div>
    {notice && <div className={css.notice} role="status">{notice}<button onClick={() => setNotice("")} aria-label="알림 닫기">×</button></div>}
    {error && <div className={css.error} role="alert">{error}{retry && <button disabled={busy} onClick={() => void submit(retry)}>같은 요청 재시도</button>}</div>}
    {!!status?.receipts.length && <section className={css.receipts} aria-label="접수 내역">
      <h2>접수 내역</h2>{status.receipts.map(receipt => {
        const visibleCard = cards?.some(card => card.goalId === receipt.goalId);
        return <div key={receipt.goalId}><button className={css.copy} onClick={() => void copy(receipt.displayId)}>{receipt.displayId} ⧉</button>
          {receipt.waiting > 0 && <span>{visibleCard ? "후속 보고 처리 대기" : "접수 완료 · 처리 대기"} · {receipt.waiting}건</span>}
          {receipt.rejected > 0 && <span>반려 {receipt.rejected}건</span>}<time dateTime={receipt.createdAt}>{dateLabel(receipt.createdAt)}</time></div>;
      })}
    </section>}
    {!online ? <div className={css.notice}>
        <span>연결을 기다리는 동안에도 새 업무를 접수할 수 있습니다.</span>
        <button type="button" onClick={() => void refresh()}>다시 조회</button>
      </div>
      : view === "BOARD" ? <section className={css.board} aria-label="보드">
          {lanes.map(key => <section className={css.lane} key={key} data-status={key}
            onDragOver={event => { if (dragging) event.preventDefault(); }}
            onDrop={event => { event.preventDefault(); if (dragging) move(dragging, key); setDragging(undefined); }}>
            <h2><button onClick={() => filter("status", filters.status === key ? "" : key)}>{statuses[key]}</button>
              <span>{visible.filter(card => card.status === key).length}</span></h2>
            {visible.filter(card => card.status === key).map(tile)}
            {key !== "DONE" && <button className={css.copy} onClick={() => setDraft(key)}>+ 작업 추가</button>}
          </section>)}
        </section>
      : <section className={css.stack} aria-label={view === "GROUP" ? "그룹" : view === "TRASH" ? "휴지통" : "스택"}>
          {!visible.length && <p className={css.notice}>{view === "TRASH" ? "휴지통이 비어 있습니다." : "표시할 업무가 없습니다."}</p>}
          {view === "GROUP" ? [...new Set(visible.map(card => card.projectId))].map(id => <details open key={id ?? "NONE"}>
            <summary>{projectLabel(projects, id)}</summary>{visible.filter(card => card.projectId === id).map(tile)}</details>)
            : visible.map(tile)}
        </section>}
    {selected && <aside className={css.detail} aria-label="업무 상세">
      <button className={css.back} onClick={() => {
        detailRequest.current++;
        setSelected("");
        setDetail(undefined);
      }}>← 목록</button>
      {detail?.goalId === selected
        ? <>
          {!online && <p className={css.notice}>재연결을 기다리는 중입니다. 입력 중인 내용은 유지됩니다.</p>}
          {error && <div className={css.error} role="alert">{error}
            {retry && <button disabled={busy || !online} onClick={() => void submit(retry)}>같은 요청 재시도</button>}</div>}
          <WorkQueueDetail key={detail.goalId} card={detail} cards={cards ?? []} projects={projects}
            disabled={!online || busy || !!retry} copy={copy} mutate={mutate} move={move} submit={submit} />
        </>
        : <p>{online ? "업무를 불러오는 중입니다." : "업무 원본 연결 대기"}</p>}
    </aside>}
    {transition && <div className={css.overlay}><form className={css.dialog}
      role="dialog" aria-modal="true" aria-labelledby="queue-transition-title"
      onKeyDown={event => { if (event.key === "Escape") setTransition(undefined); }} onSubmit={event => {
        event.preventDefault();
        const { card, value } = transition;
        const fact = new FormData(event.currentTarget).get("fact");
        setTransition(undefined);
        void mutate(card, "STATUS", { value, confirmed: value === "DONE", fact });
      }}>
      <h2 id="queue-transition-title">{statuses[transition.value]}로 이동</h2>
      {transition.value === "DONE" ? <p>결과와 검증 근거를 확인하셨습니까?</p>
        : <label>필요한 조치<textarea name="fact" maxLength={4000} required autoFocus /></label>}
      <div className={css.actions}><button type="button" onClick={() => setTransition(undefined)}>취소</button>
        <button className={css.primary} disabled={busy || !online}>{transition.value === "DONE" ? "확인 후 완료" : "상태 변경"}</button></div>
    </form></div>}
    {draft && <div className={css.overlay}><form className={css.dialog} aria-label="새 작업" onSubmit={event => {
      event.preventDefault();
      const data = new FormData(event.currentTarget);
      void submit({ route: "events", body: { requestId: crypto.randomUUID(), phase: "START", title: data.get("title"),
        fact: data.get("description"), projectId: data.get("project") || null, initialStatus: draft } });
    }}>
      <h2>새 작업</h2><label>작업명<input name="title" maxLength={160} required autoFocus /></label>
      <label>프로젝트<ProjectSelect projects={projects} /></label>
      <label>설명<textarea name="description" maxLength={4000} required={["QUESTION","APPROVAL","ERROR"].includes(draft)} /></label>
      <div className={css.actions}><button type="button" onClick={() => setDraft(undefined)}>닫기</button>
        <button className={css.primary} disabled={busy || !!retry}>접수</button></div>
    </form></div>}
  </main>;
}
