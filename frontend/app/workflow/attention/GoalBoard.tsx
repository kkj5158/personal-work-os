'use client';
import { useState, type ReactNode } from 'react';
import {
  attentionApi,
  type AttentionItem as Item,
  type AttentionFeed,
  type AttentionGroup as Group,
  type AttentionMutation,
} from '@/lib/api/attention';
import {
  GROUPS,
  itemGroup,
  sourceLabel,
  groundedSummary,
  incompleteInformation,
  chronological,
} from './cardModel';
import { WorkContent } from './WorkContent';

const labels: Record<string, string> = {
  START: '시작',
  PROGRESS: '진행 중',
  RESUMED: '재개',
  REVIEW: '승인 필요',
  VERIFY: '검증 중',
  FAILED: '실패',
  BLOCKED: '진행 막힘',
  WAIT: '입력 필요',
  RESULT: '결과 보고',
  NEEDS_USER_INPUT: '입력 필요',
  REVIEW_REQUIRED: '검토 필요',
  RESPONSE_COMPLETED: '응답 종료',
  COMPLETED: '응답 종료',
  EDIT: '직접 수정',
  USER: '직접',
  OPEN: '예정',
  DONE: '완료',
  CANCELLED: '취소',
  EXCLUDED: '제외',
};
const groups = GROUPS.map((g, i) => ({ ...g, name: ['진행 중', '확인 완료', '나중에 확인'][i] }));
const phase = (i: Item) => i.goal?.phase || i.source.intent;
const attention = (i: Item) =>
  itemGroup(i) === 'ACTIVE' &&
  (['NEEDS_USER_INPUT', 'WAIT', 'REVIEW', 'REVIEW_REQUIRED', 'FAILED', 'BLOCKED'].includes(phase(i)) ||
    !!i.goal?.conflicts.length);
const summary = (i: Item) => i.goal?.report['요청'] || i.content?.request?.text || groundedSummary(i).text;
const stamp = (s: string) =>
  new Date(s).toLocaleString('ko-KR', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });
const who = (s: string) => labels[s] || sourceLabel(s);
const tabs = ['체크리스트', '활동 기록', '작업 보고서', '메모'];
type Props = {
  feed: AttentionFeed;
  mode: 'STACK' | 'GROUP';
  disabled: boolean;
  cleanup: ReactNode;
  onDragHold: (v: boolean) => void;
  onMove: (i: Item, g: Group) => void;
  onSource: (i: Item) => void;
  onComplete: (i: Item) => void;
  mutate: (work: () => Promise<AttentionMutation>) => Promise<AttentionMutation | null>;
};
type Draft = { memo?: string; memoRevision?: number; name?: string; title?: string; revision?: number };

export default function GoalBoard({
  feed,
  mode,
  disabled,
  cleanup,
  onDragHold,
  onMove,
  onSource,
  onComplete,
  mutate,
}: Props) {
  const [selected, setSelected] = useState<string>(),
    [sort, setSort] = useState('created'),
    [project, setProject] = useState(''),
    [focus, setFocus] = useState(''),
    [state, setState] = useState(''),
    [tab, setTab] = useState(0),
    [drag, setDrag] = useState<Item>(),
    [drafts, setDrafts] = useState<Record<string, Draft>>({});
  const [older,setOlder]=useState<{key:string;rows:NonNullable<Item['goal']>['history'];failed?:boolean}>();
  const base = feed.items.filter(
    (i) => (!project || project === (i.projectLabel || '미분류')) && (!state || state === phase(i)),
  );
  const count = base.filter(attention).length;
  const rows = base
    .filter((i) => (focus === 'needs' ? attention(i) : !focus || itemGroup(i) === focus))
    .sort((a, b) => {
      if (sort === 'recent') return Date.parse(b.updatedAt) - Date.parse(a.updatedAt) || chronological(a, b);
      if (sort === 'progress')
        return (b.goal?.progress ?? -1) - (a.goal?.progress ?? -1) || chronological(a, b);
      if (sort === 'manual')
        return (a.goal?.rank ?? Infinity) - (b.goal?.rank ?? Infinity) || chronological(a, b);
      return chronological(a, b);
    });
  const item = rows.find((i) => i.id === selected) ?? rows[0],
    goal = item?.goal,
    draft = drafts[item?.id] ?? {};
  const historyKey = item?.id + ':' + feed.queueRevision;
  const history = [...(goal?.history ?? []), ...(older?.key===historyKey?older.rows:[])];
  const [loading,setLoading]=useState(false);
  async function moreActivity(){
    if(!goal || loading)return;
    setLoading(true);
    const prior=older?.key===historyKey?older.rows:[];
    try {
      const rows=await attentionApi.activity(item.id,history.length,feed.queueRevision);
      setOlder({key:historyKey,rows:[...prior,...rows]});
    } catch {
      setOlder({key:historyKey,rows:prior,failed:true});
    } finally {setLoading(false);}
  }
  function update(patch: Draft) {
    const id = item.id;
    setDrafts((old) => ({ ...old, [id]: { ...old[id], ...patch } }));
  }
  function command(i: Item, action: string, fields: object = {}) {
    return mutate(() =>
      attentionApi.command(i.id, 'goal', {
        operationId: crypto.randomUUID(),
        expectedRevision: i.revision,
        action,
        ...fields,
      }),
    );
  }
  async function order(group: Group, beforeId?: string) {
    if (!drag || drag.id === beforeId) return;
    if (await command(drag, 'ORDER', { group, beforeId, queueRevision: feed.queueRevision })) setSort('manual');
  }
  function list(listItems: Item[], group?: Group) {
    return (
      <section
        key={group || 'stack'}
        className="wq-lane"
        onDragOver={(e) => e.preventDefault()}
        onDrop={(e) => {
          e.preventDefault();
          if (group) void order(group);
        }}
      >
        {group && (
          <h3>
            {groups.find((g) => g.id === group)?.name} <small>{listItems.length}</small>
          </h3>
        )}
        {listItems.map((i) => (
          <button
            type="button"
            key={i.id}
            className="wq-row"
            aria-pressed={item?.id === i.id}
            draggable={!disabled}
            onClick={() => {
              setSelected(i.id);
              setTab(0);
            }}
            onDragStart={() => {
              setDrag(i);
              onDragHold(true);
            }}
            onDragEnd={() => {
              setDrag(undefined);
              onDragHold(false);
            }}
            onDragOver={(e) => e.preventDefault()}
            onDrop={(e) => {
              e.stopPropagation();
              e.preventDefault();
              void order(itemGroup(i), i.id);
            }}
          >
            <span>
              <small>{i.projectLabel || '미분류'}</small>
              <time>{stamp(i.updatedAt)}</time>
            </span>
            <strong>{i.action}</strong>
            <span className="wq-description">{summary(i)}</span>
            <span>
              <b data-alert={attention(i)}>
                {itemGroup(i) === 'COMPLETED' ? '확인 완료' : labels[phase(i)] || '진행 중'}
              </b>
              <small>{who(i.source.kind)}</small>
              <progress max={100} value={i.goal?.progress ?? 0} />
              {i.goal?.total ? i.goal.done + '/' + i.goal.total : '미정'}
            </span>
          </button>
        ))}
        {!listItems.length && <p>표시할 작업이 없습니다.</p>}
      </section>
    );
  }
  const candidates = feed.items.filter((i) => i.id !== item?.id && i.source.generation?.startsWith('goal-'));
  async function correct(eventId: string, targetId: string) {
    const destination = candidates.find((i) => i.id === targetId);
    const message = destination
      ? '이 작업의 Codex 기록을 “' +
        destination.action +
        '”에 연결할까요? 남은 출처가 없는 카드는 숨김 기록에 보관됩니다.'
      : '이 Codex 작업을 새 카드로 분리할까요?';
    if (!window.confirm(message)) return;
    const result = await mutate(() =>
      attentionApi.command(item.id, 'link', {
        operationId: crypto.randomUUID(),
        eventId,
        targetId: destination?.id,
        queueRevision: feed.queueRevision,
      }),
    );
    if (result && destination) setSelected(destination.id);
  }
  const links = goal?.links.length ? goal.links : [item?.source];
  const memoChanged = draft.memo !== undefined && draft.memoRevision !== (item?.memoRevision ?? 0);
  return (
    <>
      <div className="wq-tools">
        <select aria-label="그룹 필터" value={focus} onChange={(e) => setFocus(e.target.value)}>
          <option value="">전체 작업</option>
          {groups.map((g) => (
            <option key={g.id} value={g.id}>
              {g.name}
            </option>
          ))}
        </select>
        <button aria-pressed={focus === 'needs'} onClick={() => setFocus(focus === 'needs' ? '' : 'needs')}>
          확인 필요 {count}
        </button>
        <select aria-label="프로젝트 필터" value={project} onChange={(e) => setProject(e.target.value)}>
          <option value="">모든 프로젝트</option>
          {[...new Set(feed.items.map((i) => i.projectLabel || '미분류'))].map((p) => (
            <option key={p}>{p}</option>
          ))}
        </select>
        <select aria-label="상태 필터" value={state} onChange={(e) => setState(e.target.value)}>
          <option value="">모든 상태</option>
          {[...new Set(feed.items.map(phase))].map((p) => (
            <option key={p} value={p}>
              {labels[p] || p}
            </option>
          ))}
        </select>
        <select aria-label="정렬" value={sort} onChange={(e) => setSort(e.target.value)}>
          <option value="created">생성일순</option>
          <option value="recent">최근 활동순</option>
          <option value="progress">진행률순</option>
          <option value="manual">수동 순서</option>
        </select>
        <small>조건에 맞는 작업 {rows.length}건</small>
      </div>
      <div className={'wq-layout ' + (mode === 'GROUP' ? 'wq-columns' : '') + (selected ? ' wq-selected' : '')}>
        <div className="wq-list">
          {mode === 'STACK'
            ? list(rows)
            : groups.map((g) =>
                list(
                  rows.filter((i) => itemGroup(i) === g.id),
                  g.id,
                ),
              )}
        </div>
        {item && (
          <article key={item.id} className="wq-detail" aria-label="작업 상세">
            <header>
              <button className="wq-back" onClick={() => setSelected(undefined)}>
                ← 목록
              </button>
              <small>{item.projectLabel || '미분류'}</small>
              <button disabled={disabled} onClick={() => onComplete(item)}>
                {item.status === 'COMPLETED' ? '확인 취소' : '✓ 확인 완료'}
              </button>
              <select
                aria-label="그룹 이동"
                disabled={disabled}
                value={itemGroup(item)}
                onChange={(e) => onMove(item, e.target.value as Group)}
              >
                {groups.map((g) => (
                  <option key={g.id} value={g.id}>
                    {g.name}
                  </option>
                ))}
              </select>
            </header>
            <h2>{item.action}</h2>
            <p>{summary(item)}</p>
            <div className="wq-meta">
              <b data-alert={attention(item)}>{labels[phase(item)] || '진행 중'}</b>
              {links.map((s, i) =>
                s.reference?.startsWith('anon_') && !s.url ? (
                  <small key={i}>ChatGPT에서 대화 주소를 제공하지 않았습니다. 대화 목록에서 제목으로 찾아주세요.</small>
                ) : (
                  <button key={i} onClick={() => onSource({ ...item, source: { ...item.source, ...s } })}>
                    {who(s.kind)} 원본 ↗
                  </button>
                ),
              )}
              <small>{goal?.received ? '수신 ' + stamp(goal.received) : '변경 ' + stamp(item.updatedAt)}</small>
            </div>
            {!goal?.phase && incompleteInformation(item) && (
              <p className="wq-alert">정보 부족 · 원본과 설정의 수집 동의를 확인하세요.</p>
            )}
            <div className="wq-progress">
              작업 진행률{' '}
              <small>
                {goal?.done ?? 0} / {goal?.total ?? 0} 완료
              </small>
              <strong>{goal?.progress == null ? '미정' : goal.progress + '%'}</strong>
            </div>
            <progress aria-label="작업 진행률" max={100} value={goal?.progress ?? 0} />
            <div className="wq-note">
              <strong>최근 활동</strong>
              <p>{goal?.latest || '수신한 단계별 기록이 없습니다.'}</p>
              {goal?.conflicts.map((name) => (
                <p key={name}>직접 수정 유지 · 자동 변경 보류 — {name}</p>
              ))}
            </div>
            <div className="wq-tabs">
              {tabs.map((s, n) => (
                <button key={s} aria-pressed={tab === n} onClick={() => setTab(n)}>
                  {s}
                  {!n
                    ? ' ' + (goal?.steps.length ?? 0)
                    : n === 3 && (item.memo || draft.memo !== undefined)
                      ? ' •'
                      : ''}
                </button>
              ))}
            </div>
            {tab === 0 && (
              <section>
                {goal?.steps.map((s) => (
                  <div className="wq-step" key={s.name}>
                    <label>
                      <input
                        type="checkbox"
                        disabled={disabled}
                        checked={s.state === 'DONE'}
                        onChange={(e) =>
                          void command(item, 'STEP', {
                            name: s.name,
                            state: e.target.checked ? 'DONE' : 'OPEN',
                          })
                        }
                      />
                      <span className={s.state === 'DONE' ? 'wq-done' : ''}>{s.name}</span>
                    </label>
                    <small title={s.proof || ''}>{who(s.by)}</small>
                    <select
                      aria-label={s.name + ' 상태'}
                      disabled={disabled}
                      value={s.state}
                      onChange={(e) => void command(item, 'STEP', { name: s.name, state: e.target.value })}
                    >
                      {['OPEN', 'DONE', 'FAILED', 'EXCLUDED', 'CANCELLED'].map((k) => (
                        <option key={k} value={k}>
                          {labels[k]}
                        </option>
                      ))}
                    </select>
                  </div>
                ))}
                <form
                  onSubmit={async (e) => {
                    e.preventDefault();
                    if (
                      draft.name?.trim() &&
                      (await command(item, 'STEP', { name: draft.name.trim(), state: 'OPEN' }))
                    )
                      update({ name: '' });
                  }}
                >
                  <input
                    required
                    maxLength={160}
                    placeholder="세부 작업 추가"
                    aria-label="세부 작업 추가"
                    value={draft.name ?? ''}
                    onChange={(e) => update({ name: e.target.value })}
                  />
                  <button disabled={disabled}>＋ 추가</button>
                </form>
              </section>
            )}
            {tab === 1 && (
              <section>
                {history.map((h) => (
                  <div key={h.id} className="wq-log">
                    <small>
                      {who(h.origin)} · 발생 {stamp(h.occurred)} · 수신 {stamp(h.received)}
                    </small>
                    <p>{h.event.fact}</p>
                    {h.event.changes.map((c, n) => (
                      <p key={n}>
                        {c.name} · {labels[c.state]} {c.proof}
                      </p>
                    ))}
                    {h.origin === 'CODEX_DESKTOP' && h.event.phase === 'START' && (
                      <select
                        aria-label="작업 연결 정정"
                        disabled={disabled}
                        value=""
                        onChange={(e) => void correct(h.id, e.target.value)}
                      >
                        <option value="" disabled>
                          연결 정정…
                        </option>
                        {history.filter((row) => row.event.phase === 'START').length > 1 && (
                          <option value="split">새 카드로 분리</option>
                        )}
                        {candidates.map((i) => (
                          <option key={i.id} value={i.id}>
                            연결 후보 · {i.action} · {stamp(i.createdAt)}
                          </option>
                        ))}
                      </select>
                    )}
                  </div>
                ))}
                {!history.length && <p>기록이 없습니다.</p>}
                {older?.key===historyKey && older.failed && <p role="status">목록이 바뀌었거나 연결이 끊겼습니다. 갱신 후 다시 시도해 주세요.</p>}
                {history.length < (goal?.activityCount ?? 0) && <button disabled={loading} onClick={moreActivity}>이전 활동 더 보기 ({history.length}/{goal?.activityCount})</button>}
              </section>
            )}
            {tab === 2 && (
              <section>
                {item.content && <WorkContent content={item.content} full />}
                {['요청', '수행', '결과', '보고된 근거', '다음 행동'].map((k) => (
                  <div key={k} className="wq-log">
                    <strong>{k}</strong>
                    <p>{goal?.report[k] || (k === '요청' ? summary(item) : '미확인')}</p>
                  </div>
                ))}
                <strong>남은 일</strong>
                <p>
                  {goal?.steps
                    .filter((s) => ['OPEN', 'FAILED'].includes(s.state))
                    .map((s) => s.name)
                    .join(' · ') || '기록 없음'}
                </p>
                <p>직접 체크와 출처 보고는 독립 검증이나 배포 승인을 의미하지 않습니다.</p>
              </section>
            )}
            {tab === 3 && (
              <section>
                <textarea
                  aria-label="개인 메모"
                  rows={6}
                  maxLength={4000}
                  value={draft.memo ?? item.memo ?? ''}
                  onChange={(e) =>
                    update({ memo: e.target.value, memoRevision: draft.memoRevision ?? item.memoRevision ?? 0 })
                  }
                />
                {memoChanged && (
                  <div role="alert">
                    다른 곳에서 저장한 메모<p>{item.memo || '비어 있음'}</p>
                    <button onClick={() => update({ memoRevision: item.memoRevision ?? 0 })}>
                      내 초안으로 계속 편집
                    </button>
                  </div>
                )}
                <button
                  disabled={disabled || draft.memo === undefined || memoChanged}
                  onClick={async () => {
                    if (
                      await mutate(() =>
                        attentionApi.memo(item.id, {
                          operationId: crypto.randomUUID(),
                          expectedMemoRevision: draft.memoRevision ?? 0,
                          memo: draft.memo!,
                        }),
                      )
                    )
                      update({ memo: undefined, memoRevision: undefined });
                  }}
                >
                  메모 저장
                </button>
                <button onClick={() => update({ memo: undefined, memoRevision: undefined })}>취소</button>
              </section>
            )}
            <details>
              <summary>카드 관리</summary>
              <form
                onSubmit={async (e) => {
                  e.preventDefault();
                  if (
                    await mutate(() =>
                      attentionApi.edit(item.id, {
                        operationId: crypto.randomUUID(),
                        expectedRevision: draft.revision ?? item.revision,
                        action: draft.title ?? item.action,
                      }),
                    )
                  )
                    update({ title: undefined, revision: undefined });
                }}
              >
                <input
                  aria-label="작업 제목"
                  value={draft.title ?? item.action}
                  maxLength={100}
                  required
                  onChange={(e) => update({ title: e.target.value, revision: item.revision })}
                />
                <button disabled={disabled}>제목 저장</button>
              </form>
              <button
                disabled={disabled}
                onClick={() =>
                  void mutate(() =>
                    attentionApi.command(item.id, 'dismiss', {
                      operationId: crypto.randomUUID(),
                      expectedRevision: item.revision,
                      expectedGeneration: item.source.generation,
                    }),
                  )
                }
              >
                숨기기
              </button>
              <button
                disabled={disabled}
                onClick={() => {
                  if (window.confirm('큐에서 삭제할까요? 설정의 숨김 기록에서 복원할 수 있습니다.'))
                    void command(item, 'DELETE');
                }}
              >
                삭제
              </button>
            </details>
          </article>
        )}
      </div>
      {cleanup}
    </>
  );
}
