"use client";
import { useLogScope } from "@/lib/log/scope";
import { type ReactNode, useEffect, useRef, useState } from "react";
import { ApiError } from "@/lib/api/client";
import { closestCenter, DndContext, DragOverlay, KeyboardSensor, PointerSensor,
  useSensor, useSensors, type DragEndEvent } from "@dnd-kit/core";
import { arrayMove, SortableContext, sortableKeyboardCoordinates, useSortable,
  verticalListSortingStrategy } from "@dnd-kit/sortable";
import { CSS } from "@dnd-kit/utilities";
import { GripVertical } from "lucide-react";
import {
  errorText,
  logRequest,
  loadState,
  saveProfileOrder,
  profilePath,
  logBase,
  notifyProfileChange,
  selectedProfile,
  uploadImage,
  type Profile,
  type State,
} from "@/lib/log/api";
import { Avatar, Modal, PrivateImage } from "./LogMedia";

export function ProfileEditor({
  owner,
  profile,
  done,
  cancel,
}: {
  owner: string;
  profile?: Profile;
  done: (profile: Profile) => void;
  cancel: () => void;
}) {
  const scope = useLogScope();
  const [name, setName] = useState(profile?.name ?? ""),
    [handle, setHandle] = useState(profile?.handle ?? ""),
    [bio, setBio] = useState(profile?.bio ?? ""),
    [avatar, setAvatar] = useState<string | null>(profile?.avatar ?? null),
    [avatarFile, setAvatarFile] = useState<File | null>(null),
    [avatarPreview, setAvatarPreview] = useState(""),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const file = useRef<HTMLInputElement>(null);
  const [id] = useState(() => profile?.id ?? crypto.randomUUID());
  useEffect(() => {
    if (!avatarFile) return;
    const url = URL.createObjectURL(avatarFile);
    const timer = setTimeout(() => setAvatarPreview(url), 0);
    return () => {
      clearTimeout(timer);
      URL.revokeObjectURL(url);
    };
  }, [avatarFile]);
  async function save() {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      let next = profile
        ? await logRequest<Profile>(owner, profilePath(id, scope), "PUT", {
            name,
            handle,
            bio,
            avatar,
            revision: profile.revision,
          })
        : await logRequest<Profile>(owner, logBase(scope) + "/profiles", "POST", {
            id: id,
            name,
            handle,
            bio,
          });
      if (!profile && avatarFile) {
        const image = await uploadImage(owner, next.id, avatarFile, { scope });
        next = await logRequest<Profile>(owner, profilePath(next.id, scope), "PUT", {
          name,
          handle,
          bio,
          avatar: image,
          revision: next.revision,
        });
      }
      done(next);
      notifyProfileChange();
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  }
  async function attach(value: File | undefined) {
    if (!value) return;
    if (
      !["image/png", "image/jpeg", "image/webp"].includes(value.type) ||
      value.size > 18 * 1024 * 1024
    ) {
      setError("PNG·JPEG·WebP 사진은 18MB까지 첨부할 수 있습니다.");
      return;
    }
    if (!profile) {
      setAvatarFile(value);
      return;
    }
    setBusy(true);
    try {
      setAvatar(await uploadImage(owner, id, value, { scope }));
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="profile-manager-form">
      <h3>{profile ? "프로필 편집" : "새 프로필 추가"}</h3>
      {
        <div className="profile-manager-avatar">
          <div className="avatar avatar-large">
            {avatarFile && avatarPreview ? (
              // Avatar preview is a local, revocable blob URL.
              // eslint-disable-next-line @next/next/no-img-element
              <img src={avatarPreview} alt="새 프로필 사진" />
            ) : avatar ? (
              <PrivateImage
                owner={owner}
                profile={id}
                id={avatar}
                alt="프로필 사진"
              />
            ) : (
              "🐥"
            )}
          </div>
          <button disabled={busy} onClick={() => file.current?.click()}>
            프로필 사진 변경
          </button>
          <button
            disabled={busy}
            onClick={() => {
              setAvatar(null);
              setAvatarFile(null);
              setAvatarPreview("");
            }}
          >
            기본 이미지
          </button>
          <input
            type="file"
            hidden
            ref={file}
            accept="image/png,image/jpeg,image/webp"
            onChange={(e) => void attach(e.target.files?.[0])}
          />
        </div>
      }
      <label className="field-label" htmlFor="log-profile-name">
        표시 이름
      </label>
      <input
        autoFocus
        className="field-input"
        id="log-profile-name"
        disabled={busy}
        maxLength={100}
        value={name}
        onChange={(e) => setName(e.target.value)}
      />
      <label className="field-label" htmlFor="log-profile-handle">
        사용자 이름
      </label>
      <input
        className="field-input"
        id="log-profile-handle"
        disabled={busy}
        maxLength={32}
        value={handle}
        onChange={(e) => setHandle(e.target.value)}
      />
      <label className="field-label" htmlFor="log-profile-bio">
        소개
      </label>
      <textarea
        className="field-input"
        id="log-profile-bio"
        disabled={busy}
        rows={3}
        maxLength={4000}
        value={bio}
        onChange={(e) => setBio(e.target.value)}
      />
      {error && (
        <p className="error-banner" role="alert">
          {error}
        </p>
      )}
      <div className="dialog-buttons">
        <button className="btn-outline" disabled={busy} onClick={cancel}>
          취소
        </button>
        <button
          className="btn-dark"
          disabled={busy || !name.trim() || !handle.trim()}
          onClick={() => void save()}
        >
          {busy ? "저장 중…" : "저장"}
        </button>
      </div>
    </div>
  );
}

function SortableProfile({ profile, active, disabled, reorderable, children }: {
  profile: Profile; active: boolean; disabled: boolean; reorderable: boolean; children: ReactNode;
}) {
  const { attributes, listeners, setNodeRef, setActivatorNodeRef, transform, transition, isDragging } =
    useSortable({ id: profile.id, disabled: disabled || !reorderable });
  return (
    <div ref={setNodeRef}
      className={`profile-manager-row ${active ? "is-active" : ""} ${isDragging ? "sort-placeholder" : ""}`}
      style={{ transform: CSS.Translate.toString(transform), transition }}>
      {reorderable && <button type="button" className="profile-drag-handle" ref={setActivatorNodeRef}
        {...attributes} {...listeners} disabled={disabled} data-profile-handle={profile.id} aria-label={`${profile.name} 순서 이동`}>
        <GripVertical aria-hidden="true" size={18} />
      </button>}
      {children}
    </div>
  );
}

const orderIds = (state: State) => state.profiles.map(profile => profile.id);
const sameOrder = (a: string[], b: string[]) => a.length === b.length && a.every((id, i) => id === b[i]);

export function ProfileManager({
  state,
  close,
  change,
  activate,
  initialEdit,
  entryProfile,
  entrySettings,
  suspended,
  prepare,
}: {
  state: State;
  close: () => void;
  change: (state: State) => void;
  activate: (id: string) => Promise<void>;
  initialEdit?: string;
  entryProfile?: string | null;
  entrySettings?: React.ReactNode;
  suspended?: boolean;
  prepare?: () => Promise<boolean>;
}) {
  const scope = useLogScope();
  const [editor, setEditor] = useState<string | null>(
      initialEdit ?? (state.profiles.length ? null : "new"),
    ),
    [deleting, setDeleting] = useState<Profile | null>(null),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(false);
  const [optimistic, setOptimistic] = useState<Profile[] | null>(null);
  const [dragging, setDragging] = useState<{id: string; source: State} | null>(null);
  const [retry, setRetry] = useState<{ source: State; target: Profile[] } | null>(null);
  const [orderStatus, setOrderStatus] = useState("");
  const savingOrder = useRef(false);
  const sensors = useSensors(
    useSensor(PointerSensor, { activationConstraint: { distance: 6 } }),
    useSensor(KeyboardSensor, { coordinateGetter: sortableKeyboardCoordinates }),
  );
  const listed = optimistic ?? dragging?.source.profiles ?? state.profiles;
  const reorderable = listed.length > 1 && state.profileOrderRevision !== undefined;
  const rowLocked = busy || !!dragging;
  const dragged = listed.find(p => p.id === dragging?.id);

  async function persist(source: State, target: Profile[], focusId?: string) {
    if (savingOrder.current) return;
    const ids = target.map(p => p.id);
    if (sameOrder(orderIds(source), ids)) return;
    savingOrder.current = true;
    setBusy(true);
    setError("");
    setRetry(null);
    setOrderStatus("순서 저장 중…");
    setOptimistic(target);
    try {
      const confirmed = await saveProfileOrder(source, ids, scope);
      change(confirmed);
      notifyProfileChange();
      setOrderStatus("프로필 순서를 저장했습니다.");
    } catch (failure) {
      const remote = await loadState(scope, AbortSignal.timeout(6000)).catch(() => null);
      if (remote?.ownerId === source.ownerId) change(remote);
      setOrderStatus("");
      if (remote?.ownerId === source.ownerId && sameOrder(orderIds(remote), ids)) {
        notifyProfileChange();
        setOrderStatus("프로필 순서를 저장했습니다.");
      } else if ((failure instanceof ApiError && failure.status === 409) ||
        (remote?.ownerId === source.ownerId && remote.profileOrderRevision !== source.profileOrderRevision)) {
        setError("다른 곳에서 프로필 목록이나 순서를 변경했습니다. 현재 순서를 확인한 뒤 다시 이동해주세요.");
      } else {
        setError("프로필 순서를 저장하지 못했습니다. 연결을 확인한 뒤 다시 시도해주세요.");
        setRetry({ source, target });
      }
    } finally {
      savingOrder.current = false;
      setOptimistic(null);
      setBusy(false);
      if (focusId) requestAnimationFrame(() =>
        document.querySelector<HTMLButtonElement>(`[data-profile-handle="${focusId}"]`)?.focus());
    }
  }
  function dropped({ active, over }: DragEndEvent) {
    const source = dragging?.source;
    setDragging(null);
    if (!source || !over || active.id === over.id) return;
    const from = source.profiles.findIndex(p => p.id === active.id);
    const to = source.profiles.findIndex(p => p.id === over.id);
    if (from >= 0 && to >= 0) void persist(source, arrayMove(source.profiles, from, to), String(active.id));
  }
  async function remove() {
    if (!deleting || rowLocked) return;
    setBusy(true);
    try {
      if (prepare && !(await prepare())) return;
      const next = await logRequest<State>(
        state.ownerId,
        `${profilePath(deleting.id, scope)}/delete`,
        "POST",
        { revision: deleting.revision, confirm: true },
      );
      change(next);
      notifyProfileChange();
      setDeleting(null);
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  }
  return (
    <Modal
      title="LOG 프로필"
      suspended={suspended}
      close={() => {
        if (!busy && !dragging && !savingOrder.current) close();
      }}
      className="log-profile-manager"
    >
      <div className="dialog-inside">
        <h2 className="dialog-title">LOG 프로필</h2>
        {entrySettings && <fieldset disabled={busy || !!dragging} className="log-entry-manager-control">{entrySettings}</fieldset>}
        <p className="dialog-sub">
          프로필을 전환하면 게시글·답글·사진·보관함이 해당 프로필의 기록으로
          바뀝니다.
        </p>
        {reorderable && <p id="log-profile-drag-hint" className="dialog-sub">
          왼쪽 손잡이를 드래그하면 순서가 자동 저장됩니다.
        </p>}
        <DndContext sensors={sensors} collisionDetection={closestCenter} onDragEnd={dropped}
          onDragStart={({ active }) => {
            setDragging({ id: String(active.id), source: state });
            setError("");
            setRetry(null);
          }}
          onDragCancel={() => setDragging(null)}
          accessibility={{
            screenReaderInstructions: { draggable: "스페이스로 이동을 시작하고 방향키로 위치를 바꿉니다. 스페이스로 저장하거나 Escape로 취소하세요." },
            announcements: {
              onDragStart: ({active}) => `${orderIds(state).indexOf(String(active.id)) + 1}번째 프로필 이동을 시작했습니다.`,
              onDragOver: ({over}) => over ? `${orderIds(dragging?.source ?? state).indexOf(String(over.id)) + 1}번째 위치` : "이동할 위치를 선택하세요.",
              onDragEnd: ({over}) => over ? "프로필 이동을 마쳤습니다." : "프로필 순서가 유지됩니다.",
              onDragCancel: () => "프로필 순서 이동을 취소했습니다.",
            },
          }}>
          <SortableContext items={listed.map(p => p.id)} strategy={verticalListSortingStrategy}>
            <div className="profile-manager-list">
              {listed.map((p) => (
                <SortableProfile key={p.id} profile={p} active={p.id === selectedProfile(state)?.id}
                  disabled={busy || !!editor || !!deleting} reorderable={reorderable}>
              <Avatar owner={state.ownerId} profile={p} size="avatar-sm" />
              <div className="profile-manager-detail">
                <b>{p.name}</b>
                <small>@{p.handle}</small>
                {p.id === entryProfile && <span className="log-entry-marker">진입 프로필</span>}
              </div>
              <div className="profile-manager-ops">
                <button
                  disabled={rowLocked || p.id === selectedProfile(state)?.id}
                  onClick={() =>
                    void activate(p.id)
                      .then(close)
                      .catch((e) => setError(errorText(e)))
                  }
                >
                  {p.id === selectedProfile(state)?.id ? "사용 중" : "전환"}
                </button>
                <button
                  disabled={rowLocked}
                  onClick={() => {
                    setEditor(p.id);
                    setDeleting(null);
                  }}
                >
                  편집
                </button>
                <button
                  className="danger"
                  disabled={rowLocked || state.profiles.length === 1}
                  onClick={() => {
                    setDeleting(p);
                    setEditor(null);
                  }}
                >
                  삭제
                </button>
              </div>
                </SortableProfile>
              ))}
            </div>
          </SortableContext>
          <DragOverlay dropAnimation={null}>
            {dragged && <div aria-hidden="true" className="profile-manager-row sort-overlay">
              <GripVertical size={18} />
              <Avatar owner={state.ownerId} profile={dragged} size="avatar-sm" />
              <div className="profile-manager-detail"><b>{dragged.name}</b><small>@{dragged.handle}</small></div>
            </div>}
          </DragOverlay>
        </DndContext>
        <div role="status" className="profile-order-status">{orderStatus}</div>
        {retry && <button className="btn-quiet" disabled={rowLocked}
          onClick={() => void persist(retry.source, retry.target)}>순서 저장 다시 시도</button>}
        {deleting && (
          <div className="profile-manager-confirm">
            <b>{deleting.name} 프로필을 삭제할까요?</b>
            <p>
              공유 프로필이 LOG와 다이어트 LOG의 목록에서 숨겨집니다.
              게시글 또는 임시저장이 남아 있는 프로필은 삭제할 수 없습니다.
            </p>
            <div className="dialog-buttons">
              <button
                className="btn-outline"
                disabled={rowLocked}
                onClick={() => setDeleting(null)}
              >
                취소
              </button>
              <button
                className="btn-dark"
                disabled={rowLocked}
                onClick={() => void remove()}
              >
                프로필 삭제 확인
              </button>
            </div>
          </div>
        )}
        <button
          className="profile-manager-create"
          disabled={rowLocked}
          onClick={() => {
            setEditor("new");
            setDeleting(null);
          }}
        >
          ＋ 새 프로필 추가
        </button>
        {editor && (
          <ProfileEditor
            key={editor}
            owner={state.ownerId}
            profile={state.profiles.find((p) => p.id === editor)}
            cancel={() => setEditor(null)}
            done={(profile) => {
              setEditor(null);
              change({
                ...state,
                profiles: state.profiles.some(p => p.id === profile.id)
                  ? state.profiles.map(p => p.id === profile.id ? profile : p)
                  : [...state.profiles, profile],
                activeProfileId: state.activeProfileId ?? profile.id,
              });
            }}
          />
        )}
        {error && (
          <p className="error-banner" role="alert">
            {error}
          </p>
        )}
        <p className="manager-banner">
          POS 로그인은 그대로 유지됩니다. 기록은 내 계정의 서버에 안전하게
          저장됩니다.
        </p>
        <div className="dialog-buttons">
          <button className="btn-dark" disabled={rowLocked} onClick={close}>
            완료
          </button>
        </div>
      </div>
    </Modal>
  );
}
