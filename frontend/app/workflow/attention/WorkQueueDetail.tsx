
"use client";

import { useState } from "react";
import {
  actionNames, actors, dateLabel, progressLabel, projectLabel, reportFields, stages, statuses,
  type Card, type Detail, type Item, type Project, type Status, type Write,
} from "./queueModel";
import css from "./workQueue.module.css";

const tabs = ["개요", "보고서", "활동 이력", "연결 자료", "메모"] as const;

export function Options({ values }: { values: Readonly<Record<string, string>> }) {
  return <>{Object.entries(values).map(([key, name]) => <option key={key} value={key}>{name}</option>)}</>;
}

export function ProjectSelect({ projects, value }: { projects: Project[]; value?: string }) {
  return <select name="project" defaultValue={value ?? ""}><option value="">프로젝트 없음</option>
    {projects.map(project => <option key={project.id} value={project.id}>{project.title}</option>)}</select>;
}

export function Progress({ card }: { card: Card }) {
  return <div className={css.progress}><progress max={100} value={card.progress ?? 0} aria-label="진행률" />
    <strong>{progressLabel(card)}</strong></div>;
}

function safeLink(url?: string) {
  if (!url) return false;
  try {
    const target = new URL(url);
    return target.protocol === "https:" && !target.username && !target.password
      || /^codex:\/\/threads\/[0-9a-fA-F-]{36}$/.test(url);
  } catch { return false; }
}

export function WorkQueueDetail({ card, cards, projects, disabled, copy, mutate, move, submit }: {
  card: Detail; cards: Card[]; projects: Project[]; disabled: boolean;
  copy: (value: string) => Promise<void>;
  mutate: (card: Card, operation: string, args?: Record<string, unknown>) => Promise<boolean>;
  move: (card: Card, status: Status) => void;
  submit: (command: Write) => Promise<boolean>;
}) {
  const [tab, setTab] = useState<typeof tabs[number]>("개요");
  const [editRevision, setEditRevision] = useState<number>();
  const [memoDraft, setMemoDraft] = useState<{ text: string; revision: number }>();
  const [itemEdit, setItemEdit] = useState<string>();
  const [selection, setSelection] = useState<string[]>([]);
  const trashed = card.availability === "TRASH";
  const items = Object.entries(card.checklist ?? {});
  const interventions = Object.values(card.interventions ?? {});
  if (!interventions.length && card.intervention?.key)
    interventions.push({ ...card.intervention, key: card.intervention.key });
  const action = (operation: string, args?: Record<string, unknown>) => void mutate(card, operation, args);
  const check = (id: string, item: Item, state: string) =>
    action("CHECK", { changes: [{ id, name: item.name, state, proof: item.proof }] });

  return <>
    <header className={css.detailHeader} data-status={card.status}>
      <div className={css.meta}><span>{projectLabel(projects, card.projectId)}</span>
        <button className={css.copy} aria-label={card.displayId + " 복사"} onClick={() => void copy(card.displayId)}>{card.displayId} ⧉</button></div>
      <h2>{card.title}</h2><p><strong className={css.statusChip}>{statuses[card.status]}</strong> {stages[card.stage]} · {actors[card.actor]}</p>
      <Progress card={card} />
      {!trashed ? <div className={css.actions}>
        <select aria-label="상태 변경" value={card.status} disabled={disabled} onChange={event => move(card, event.target.value as Status)}>
          <Options values={statuses} /></select>
        <button disabled={disabled} onClick={() => setEditRevision(editRevision === undefined ? card.revision : undefined)}>
          {editRevision === undefined ? "편집" : "편집 닫기"}
        </button>
        <button disabled={disabled} onClick={() => action("PIN", { value: !card.pinned, order: Date.now() })}>{card.pinned ? "고정 해제" : "고정"}</button>
        {card.status === "REVIEW" && <button className={css.primary} disabled={disabled} onClick={() => move(card, "DONE")}>결과 확인 후 완료</button>}
      </div> : <div className={css.actions}>
        <button disabled={disabled} onClick={() => action("RESTORE")}>복구</button>
        <button className={css.danger} disabled={disabled} onClick={() => {
          if (window.confirm(card.displayId + "를 영구 삭제할까요?")) action("DELETE", { confirmed: true });
        }}>영구 삭제</button>
      </div>}
    </header>
      {interventions.map(entry => <div className={css.error} key={entry.key}>{statuses[entry.kind]} · {entry.fact}
        {!trashed && <button disabled={disabled} onClick={() => action("STATUS", {
          value: "ACTIVE", resolveIntervention: true, intervention: entry.key,
        })}>개입 해결</button>}</div>)}
    {editRevision !== undefined && !trashed && <form className={css.form} onSubmit={async event => {
      event.preventDefault();
      const data = new FormData(event.currentTarget);
      if (await mutate({ ...card, revision: editRevision }, "EDIT", { title: data.get("title"),
        projectId: data.get("project") || null, description: data.get("description"), stage: data.get("stage") }))
        setEditRevision(undefined);
    }}>
      <label>작업명<input defaultValue={card.title} name="title" maxLength={160} required /></label>
      <label>프로젝트<ProjectSelect projects={projects} value={card.projectId} /></label>
      <label>설명<textarea name="description" defaultValue={card.description ?? ""} maxLength={4000} /></label>
      <label>단계<select name="stage" defaultValue={card.stage}><Options values={stages} /></select></label>
      {editRevision !== card.revision && <div className={css.notice}>
        <span>편집 중 업무가 변경됐습니다. 현재 입력을 유지할 수 있습니다.</span>
        <button type="button" disabled={disabled} onClick={() => setEditRevision(card.revision)}>최신 버전으로 저장 준비</button>
      </div>}
      <button disabled={disabled || editRevision !== card.revision}>업무 저장</button>
    </form>}
    <nav className={css.tabs} aria-label="상세 탭">{tabs.map(name =>
      <button key={name} aria-pressed={tab === name} onClick={() => setTab(name)}>{name}</button>)}</nav>
    <div className={css.detailBody}>
      {tab === "개요" && <>
        {card.description && <section><h3>목적</h3><p>{card.description}</p></section>}
        {card.fact && <section><h3>현재 상황</h3><p>{card.fact}</p></section>}
        <section><h3>체크리스트</h3>
          {!items.length && <p>체크리스트 항목이 없습니다.</p>}
          {items.map(([id, item]) => {
            const excluded = ["EXCLUDED", "CANCELLED"].includes(item.state);
            return <div className={css.checkItem} key={id}>
              <label><input type="checkbox" aria-label={item.name + " 완료"} disabled={disabled || trashed || excluded} checked={item.state === "DONE"}
                onChange={() => check(id, item, item.state === "DONE" ? "OPEN" : "DONE")} /> {item.name}</label>
              {item.proof && <p>{item.proof}{item.checkedBy === "REPORTED" && " · AI 보고"}</p>}
              {excluded && <p>산정 제외</p>}
              {!trashed && <div className={css.actions}>
                <button disabled={disabled} onClick={() => check(id, item, excluded ? "OPEN" : "EXCLUDED")}>{excluded ? "복원" : "제외"}</button>
                <button disabled={disabled} onClick={() => setItemEdit(itemEdit === id ? undefined : id)}>수정</button>
                <button disabled={disabled} onClick={() => check(id, item, "DELETE")}>삭제</button>
                <label><input type="checkbox" checked={selection.includes(id)} onChange={event =>
                  setSelection(current => event.target.checked ? [...current, id] : current.filter(key => key !== id))} /> 분리할 항목</label>
              </div>}
              {!trashed && itemEdit === id && <form className={css.form} onSubmit={async event => {
                event.preventDefault();
                const data = new FormData(event.currentTarget);
                if (await mutate(card, "CHECK", { changes: [{ id, name: data.get("name"),
                  proof: data.get("proof"), state: item.state }] })) setItemEdit(undefined);
              }}>
                <label>항목명<input name="name" defaultValue={item.name} maxLength={160} required /></label>
                <label>완료 근거<textarea name="proof" defaultValue={item.proof} maxLength={800} /></label>
                <button disabled={disabled}>항목 저장</button>
              </form>}
            </div>;
          })}
          {!trashed && <form className={css.inline} onSubmit={async event => {
            event.preventDefault();
            const form = event.currentTarget;
            const name = new FormData(form).get("name");
            if (await mutate(card, "CHECK", { changes: [{ name, state: "OPEN" }] })
              && new FormData(form).get("name") === name) form.reset();
          }}><input name="name" aria-label="새 체크리스트 항목" maxLength={160} placeholder="새 항목" required />
            <button disabled={disabled}>추가</button></form>}
        </section>
        {!trashed && <section><h3>정리</h3>
          {!!selection.length && <form className={css.inline} onSubmit={async event => {
            event.preventDefault();
            const data = new FormData(event.currentTarget);
            if (await submit({ route: "events", body: { phase: "START", requestId: crypto.randomUUID(), title: data.get("title"),
              projectId: card.projectId ?? null, split: { fromGoalId: card.goalId, expectedRevision: card.revision, itemIds: selection } } }))
              setSelection([]);
          }}><input name="title" aria-label="분리할 새 작업명" maxLength={160} placeholder="새 작업명" required />
            <button disabled={disabled}>선택 항목 분리</button></form>}
          <form className={css.inline} onSubmit={event => {
            event.preventDefault();
            const id = new FormData(event.currentTarget).get("source");
            const source = cards.find(candidate => candidate.goalId === id);
            if (source && window.confirm(source.displayId + "를 현재 카드에 병합할까요?"))
              action("MERGE", { otherGoalId: source.goalId, otherExpectedRevision: source.revision });
          }}><select name="source" aria-label="병합 대상" required><option value="">병합 대상 선택</option>
            {cards.filter(candidate => candidate.goalId !== card.goalId && candidate.availability === "ACTIVE")
              .map(candidate => <option key={candidate.goalId} value={candidate.goalId}>{candidate.displayId} · {candidate.title}</option>)}</select>
            <button disabled={disabled}>병합</button></form>
          <button className={css.danger} disabled={disabled} onClick={() => action("TRASH")}>휴지통으로 이동</button>
        </section>}
      </>}
      {tab === "보고서" && <section>
        {!Object.values(card.report ?? {}).some(Boolean) && <p>도착한 보고서가 없습니다.</p>}
        {Object.entries(reportFields).map(([key, name]) => {
          const value = card.report?.[key as keyof typeof reportFields];
          return value ? <div className={css.reportRow} key={key}><h3>{name}</h3><p>{value}</p></div> : null;
        })}</section>}
      {tab === "활동 이력" && <ol className={css.history}>{card.history?.map(item => <li key={item.id}>
        <strong>{actionNames[item.action] ?? item.action} · {actors[item.actor]}</strong>
        <time dateTime={item.createdAt}>{dateLabel(item.createdAt)}</time>{item.fact && <p>{item.fact}</p>}</li>)}</ol>}
      {tab === "연결 자료" && <section>
        <div className={css.actions}>
          <button onClick={() => void copy("WQ-GOAL=" + card.goalId)}>Codex 인계 문구 복사</button>
          <button onClick={() => { const url = new URL(location.pathname, location.origin); url.searchParams.set("goal", card.goalId); void copy(url.href); }}>카드 링크 복사</button>
        </div>
        <ul className={css.history}>
          {card.sources?.map((source, index) => <li key={index}>{safeLink(source.url)
            ? <a href={source.url} target="_blank" rel="noreferrer">{actors[source.actor]} 원본</a>
            : <span>{actors[source.actor]} · 연결됨</span>}</li>)}
          {card.links?.map((link, index) => <li key={link.url + index}>{safeLink(link.url) && <a href={link.url} target="_blank" rel="noreferrer">{link.label}</a>}
            {!trashed && <button disabled={disabled} onClick={() => action("LINKS", {
              links: card.links.filter((_, position) => index !== position),
            })}>연결 제거</button>}</li>)}
        </ul>
        {!trashed && <form className={css.inline} onSubmit={async event => {
          event.preventDefault();
          const form = event.currentTarget;
          const data = new FormData(form);
          const link = { label: data.get("label"), url: data.get("url") };
          if (await mutate(card, "LINKS", { links: [...card.links, link] })) {
            const draft = new FormData(form);
            if (draft.get("label") === link.label && draft.get("url") === link.url) form.reset();
          }
        }}>
          <input name="label" aria-label="자료 이름" placeholder="자료 이름" maxLength={160} required />
          <input name="url" aria-label="자료 URL" placeholder="https://" type="url" maxLength={2048} required />
          <button disabled={disabled}>연결 추가</button>
        </form>}
      </section>}
      {tab === "메모" && <form className={css.form} onSubmit={async event => {
        event.preventDefault();
        if (memoDraft && await mutate({ ...card, revision: memoDraft.revision }, "MEMO", { memo: memoDraft.text }))
          setMemoDraft(undefined);
      }}>
        <label>개인 메모<textarea disabled={trashed} name="memo" value={memoDraft?.text ?? card.memo ?? ""}
          onChange={event => setMemoDraft({ text: event.target.value, revision: memoDraft?.revision ?? card.revision })}
          maxLength={12000} rows={8} /></label>
        {memoDraft && memoDraft.revision !== card.revision && <div className={css.notice}>
          <span>메모 편집 중 업무가 변경됐습니다. 현재 입력을 유지할 수 있습니다.</span>
          <button type="button" disabled={disabled} onClick={() => setMemoDraft({ ...memoDraft, revision: card.revision })}>
            최신 버전으로 저장 준비
          </button>
        </div>}
        {!trashed && <button disabled={disabled || !memoDraft || memoDraft.revision !== card.revision}>메모 저장</button>}
      </form>}
    </div>
  </>;
}
