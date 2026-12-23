"use client";

import { useRef, useState } from "react";
import { BookOpen, BriefcaseBusiness, ChevronDown, ChevronRight, History, House, Info, Leaf, NotebookPen, Pin, Wallet, X } from "lucide-react";
import { ApiError } from "@/lib/api/client";
import { errorText, saveEntryProfiles, type LogScope, type State } from "@/lib/log/api";
import { LOG_ENTRIES, logEntryChanges, type EntryProfiles, type LogEntryKey } from "@/lib/log/entryProfiles";
import { Avatar, Modal } from "./LogMedia";

const entryIcons = { BLOG: House, DIET: Leaf, MONEY: Wallet, STUDY: BookOpen, WORK: BriefcaseBusiness, TRAINING: NotebookPen };

export const entryControl = (target: EventTarget | null) =>
  target instanceof Element && !!target.closest("[data-log-entry-control], .log-entry-dialog");

export function EntrySettingsButton({ open, menu = false, disabled, badge }: {
  open: () => void;
  menu?: boolean;
  disabled?: boolean;
  badge?: string;
}) {
  return <button type="button" data-log-entry-control
    className={menu ? "log-entry-menu-button" : badge ? "log-entry-badge" : "log-entry-header-button"}
    aria-label={badge ? `진입 프로필 설정 · ${badge}` : undefined}
    disabled={disabled} onClick={open}>
    <Pin size={15} aria-hidden="true" />
    {badge ?? "진입 프로필 설정"}
    {menu && <ChevronRight size={16} aria-hidden="true" />}
  </button>;
}

export function EntryProfileDialog({ entry, state, scope, close, saved, reload }: {
  entry: LogEntryKey;
  state: State & { entryProfiles: EntryProfiles };
  scope: LogScope;
  close: () => void;
  saved: (next: EntryProfiles, previous: EntryProfiles) => void;
  reload: () => Promise<State>;
}) {
  const [base, setBase] = useState(state.entryProfiles);
  const [draft, setDraft] = useState(base.selections);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const saving = useRef(false);
  const changes = logEntryChanges(base.selections, draft);
  const hasChanges = Object.keys(changes).length > 0;
  const closeIfIdle = () => { if (!saving.current) close(); };

  async function save() {
    if (saving.current || !hasChanges) return;
    saving.current = true;
    setBusy(true);
    setError("");
    try {
      const result = await saveEntryProfiles(base, changes, scope);
      saved(result, base);
    } catch (failure) {
      setError(errorText(failure));
      if (failure instanceof ApiError && failure.status === 409) {
        // Refresh unchanged rows while retaining the user's deliberate edits.
        const latest = await reload().catch(() => null);
        if (latest?.ownerId === base.ownerId && latest.entryProfiles) {
          setBase(latest.entryProfiles);
          setDraft({ ...latest.entryProfiles.selections, ...changes });
        }
      }
    } finally {
      saving.current = false;
      setBusy(false);
    }
  }

  return <Modal title="진입 프로필 설정" close={closeIfIdle} dismissOnBackdrop={false}
    className="log-entry-dialog">
    <form data-log-entry-control className="log-entry-form" onSubmit={event => {
      event.preventDefault();
      void save();
    }}>
      <header>
        <h2><Pin size={20} aria-hidden="true" />진입 프로필 설정</h2>
        <button type="button" className="icon-btn" aria-label="닫기" autoFocus disabled={busy} onClick={closeIfIdle}>
          <X size={19} aria-hidden="true" />
        </button>
      </header>
      <div className="log-entry-body">
        <p>각 LOG를 열 때 처음 보여줄 프로필을 선택하세요.</p>
        <div className="log-entry-columns" aria-hidden="true"><span>LOG 화면</span><span>진입 프로필</span></div>
        {LOG_ENTRIES.map(([key, name]) => {
          const Icon = entryIcons[key];
          const id = draft[key];
          const profile = state.profiles.find(item => item.id === id);
          const display = profile && (state.profiles.some(item => item.id !== id && item.name === profile.name)
            ? `${profile.name} (@${profile.handle})` : profile.name);
          return <label key={key} className="log-entry-row" data-current={key === entry}
            data-changed={Object.hasOwn(changes, key)}>
            <span className="log-entry-label"><Icon size={17} aria-hidden="true" />{name}
              {key === entry && <small>현재</small>}
            </span>
            <span className="log-entry-select">
              <span className="log-entry-select-value" aria-hidden="true">
                {profile ? <Avatar owner={state.ownerId} profile={profile} size="avatar-sm" /> :
                  <History size={16} />}
                <b title={display}>{display ?? (id ? "사용할 수 없는 프로필" : "미설정")}</b>
                <ChevronDown size={14} />
              </span>
              <select aria-label={`${name} 진입 프로필`} disabled={busy} value={id ?? ""}
                onChange={event => setDraft({ ...draft, [key]: event.target.value || null })}>
                <option value="">미설정</option>
                {id && !profile && <option value={id} disabled>사용할 수 없는 프로필</option>}
                {state.profiles.map(item => <option key={item.id} value={item.id}>
                  {item.name} (@{item.handle})
                </option>)}
              </select>
            </span>
          </label>;
        })}
        <p className="log-entry-tip"><Info size={16} aria-hidden="true" /><span>
          화면에서 다른 프로필로 전환해도 이 설정은 유지됩니다.<br />
          미설정 시 마지막으로 사용한 프로필이 열립니다.
        </span></p>
        {error && <p className="error-banner" role="alert">{error}</p>}
      </div>
      <footer>
        <button type="button" className="btn-outline" disabled={busy} onClick={closeIfIdle}>취소</button>
        <button type="submit" className="log-entry-save" disabled={busy || !hasChanges}>
          {busy ? "저장 중…" : "저장"}
        </button>
      </footer>
    </form>
  </Modal>;
}
