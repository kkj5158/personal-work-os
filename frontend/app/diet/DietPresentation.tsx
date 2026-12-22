"use client";

import { useEffect, useRef, useState } from "react";
import { ImagePlus, UserRound } from "lucide-react";
import { apiClient } from "@/lib/api/client";
import { encodeImage } from "@/lib/api/imageUpload";
import { publishEntityChange, subscribeEntityChanges } from "@/lib/windowSync";
import { WorkLogModal } from "../worklog/WorkLogModal";
import { boardBase, type Board } from "./boardStore";
import { PrivateImage } from "./BoardPage";
import { Avatar } from "../blog/LogMedia";
import { ProfileManager } from "../blog/LogProfiles";
import {
  activateWebLogProfile, loadState, notifyProfileChange, rememberWebLogSelection,
  selectedProfile, subscribeProfiles, webLogSelection, type State,
} from "@/lib/log/api";
import { LogScopeContext } from "@/lib/log/scope";
import "../blog/log.css";
import "./diet-presentation.css";

type Profile = { name: string; motto: string; bio: string; goals: string; weights: number[]; revision: number };
type Presentation = { profile: Profile; images: { slot: number; mediaId: string }[] };
const endpoint = "/api/diet/presentation";
const labels = ["과거의 나", "새로운 나", "내가 원하는 모습"];

export default function DietPresentation({ showProfile = false }: { showProfile?: boolean }) {
  const [state, setState] = useState<Presentation | null>(null);
  const [draft, setDraft] = useState<Profile | null>(null);
  const [weightsOnly, setWeightsOnly] = useState(false);
  const [profiles, setProfiles] = useState<State | null>(null);
  const profileRead = useRef(0);
  const [profileError, setProfileError] = useState("");
  const [manager, setManager] = useState<{ edit?: string } | null>(null);
  const [slot, setSlot] = useState<number | null>(null);
  const [library, setLibrary] = useState<Board | null>(null);
  const [libraryError, setLibraryError] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [generation, setGeneration] = useState(0);
  const image = (index: number) => state?.images.find(item => item.slot === index)?.mediaId;
  const slotLabel = (index: number) => labels[Math.floor(index / 5)] + " " + (index < 10 ? state?.profile.weights[index % 5] + " kg" : (index % 5 + 1));
  const profile = selectedProfile(profiles);

  useEffect(() => {
    const controller = new AbortController();
    apiClient.get<Presentation>(endpoint, controller.signal).then(result => {
      if (!controller.signal.aborted) setState(current => !current || current.profile.revision <= result.profile.revision ? result : current);
    }).catch(error => { if (!controller.signal.aborted) setError(error.message); });
    return () => controller.abort();
  }, [generation]);
  useEffect(() => {
    const refresh = () => setGeneration(value => value + 1);
    const unsubscribe = subscribeEntityChanges(event => { if (event.entityType === "diet" && event.entityId === "presentation") refresh(); });
    window.addEventListener("focus", refresh);
    return () => { unsubscribe(); window.removeEventListener("focus", refresh); };
  }, []);
  useEffect(() => {
    if (!showProfile) return;
    const refresh = () => {
      const request = ++profileRead.current;
      loadState("diet").then(result => {
        if (request === profileRead.current) {
          const next = webLogSelection(result);
          rememberWebLogSelection(next);
          setProfiles(next);
          setProfileError("");
        }
      }).catch(() => { if (request === profileRead.current) setProfileError("공유 프로필을 불러오지 못했습니다."); });
    };
    refresh();
    const unsubscribe = subscribeProfiles("diet", refresh);
    window.addEventListener("focus", refresh);
    return () => { profileRead.current++; unsubscribe(); window.removeEventListener("focus", refresh); };
  }, [showProfile]);

  async function save(operation: () => Promise<Presentation>) {
    setBusy(true);
    setError("");
    try {
      setState(await operation());
      setDraft(null);
      setSlot(null);
      publishEntityChange({ entityType: "diet", entityId: "presentation", revision: Date.now() });
    } catch (error) {
      setError(error instanceof Error ? error.message : "변경 사항을 저장하지 못했습니다.");
    } finally {
      setBusy(false);
    }
  }

  function edit(index: number) {
    setSlot(index);
    setLibrary(null);
    setLibraryError("");
    setError("");
  }

  async function loadLibrary() {
    setLibraryError("");
    try { setLibrary(await apiClient.get<Board>(boardBase)); }
    catch { setLibraryError("갤러리를 불러오지 못했습니다."); }
  }

  const libraryItems = library?.blocks.filter(block => block.mediaId != null) ?? [];
  if (!state) return <p role={error ? "alert" : "status"}>{error || "프로필과 갤러리를 불러오는 중…"} {error &&
    <button onClick={() => { setError(""); setGeneration(value => value + 1); }}>다시 불러오기</button>}</p>;

  return <LogScopeContext.Provider value="diet">
    {showProfile && <section className="diet-vision-panel diet-profile" aria-label="프로필">
      <button className="diet-avatar" aria-label="프로필 사진 편집" disabled={!profiles} onClick={() => setManager({ edit: profile?.id })}>
        {profile && profiles ? <Avatar owner={profiles.ownerId} profile={profile}/> : <UserRound size={30} aria-hidden="true"/>}
      </button>
      <div className="diet-profile-copy">
        <h2>{profile?.name || "프로필"}</h2>
        {profile && <small>@{profile.handle}</small>}
        {state.profile.motto && <strong>{state.profile.motto}</strong>}
        {profile?.bio && <p>{profile.bio}</p>}
        {state.profile.goals && <p>{state.profile.goals}</p>}
        {profileError && <p role="alert">{profileError}</p>}
      </div>
      <div className="diet-profile-actions">
        <button disabled={!profiles} onClick={() => setManager({})}>프로필 관리</button>
        <button onClick={() => { setError(""); setWeightsOnly(false); setDraft(state.profile); }}>다이어트 설정</button>
      </div>
    </section>}
    {manager && profiles && <div className="pos-log"><ProfileManager state={profiles} initialEdit={manager.edit}
      close={() => setManager(null)} change={result => {
        profileRead.current++;
        const next = webLogSelection(result);
        rememberWebLogSelection(next);
        setProfiles(next);
      }} activate={async id => {
        const next = await activateWebLogProfile(profiles, id, "diet");
        profileRead.current++;
        rememberWebLogSelection(next);
        setProfiles(next);
        notifyProfileChange(next.sharedJournal ? undefined : "diet");
      }}/></div>}
    <section className="diet-vision-panel" aria-label="나의 변화 과정">
      <header><h2>나의 변화 과정</h2>
        <button onClick={() => { setError(""); setWeightsOnly(true); setDraft(state.profile); }}>체중 열 편집</button>
      </header>
      <div className="diet-vision-scroll">
        <div className="diet-vision-grid">
          <span/>{state.profile.weights.map((value, index) => <b key={index}>{value} <small>kg</small></b>)}
          {labels.map((label, row) => <div className="diet-vision-row" key={label}>
            <strong>{label}</strong>
            {Array.from({ length: 5 }, (_, column) => {
              const index = row * 5 + column;
              const media = image(index);
              return <div className="diet-vision-slot" key={index}>
                <button aria-label={slotLabel(index) + (media ? " 확대 및 편집" : " 등록")} onClick={() => edit(index)}>
                  {media ? <PrivateImage id={media} inline/> : <><ImagePlus size={16} aria-hidden="true"/><small>사진 등록</small></>}
                </button>
              </div>;
            })}
          </div>)}
        </div>
      </div>
    </section>
    {draft && <WorkLogModal titleId="diet-profile-editor" title={weightsOnly ? "체중 열 편집" : "다이어트 설정"} onClose={() => { if (!busy) setDraft(null); }}>
      <form className="diet-form" onSubmit={event => { event.preventDefault(); void save(() => apiClient.put(endpoint, { ...draft, updateIdentity: false })); }}>
        {weightsOnly ? <div className="diet-weight-columns">{draft.weights.map((value, index) => <label key={index}>열 {index + 1} (kg)
          <input type="number" min="0.01" max="1000000" step="any" required value={value || ""}
            onChange={event => setDraft({ ...draft, weights: draft.weights.map((previous, column) => column === index ? Number(event.target.value) : previous) })}/>
        </label>)}</div> : <>
          <label>동기부여 문구<input maxLength={200} value={draft.motto} onChange={event => setDraft({ ...draft, motto: event.target.value })}/></label>
          <label>목표<textarea rows={3} maxLength={4000} value={draft.goals} onChange={event => setDraft({ ...draft, goals: event.target.value })}/></label>
        </>}
        {error && <p role="alert">{error}</p>}
        <button className="primary" disabled={busy}>저장</button>
      </form>
    </WorkLogModal>}
    {slot !== null && <WorkLogModal titleId="diet-vision-editor" title={slotLabel(slot)} onClose={() => { if (!busy) setSlot(null); }}>
      <div className="diet diet-form">
        {image(slot) && <div className="diet-vision-preview"><PrivateImage id={image(slot)!}/></div>}
        <label>사진 업로드<input type="file" accept="image/png,image/jpeg,image/webp,image/gif" disabled={busy}
          onChange={event => {
            const file = event.target.files?.[0];
            if (file) void save(async () => apiClient.put(endpoint + "/images/" + slot,
              { ...await encodeImage(file), revision: state.profile.revision }));
          }}/></label>
        <div className="diet-inline">
          <button onClick={() => void loadLibrary()} disabled={busy}>갤러리에서 선택</button>
          {image(slot) && <button disabled={busy} onClick={() => void save(() => apiClient.put(endpoint + "/images/" + slot,
            { revision: state.profile.revision }))}>이 위치에서 제거</button>}
        </div>
        {error && <p role="alert">{error}</p>}
        {libraryError && <p role="alert">{libraryError}</p>}
        {library && (libraryItems.length ? <div className="diet-vision-library">
          {libraryItems.map((block, index) => <button key={block.id} disabled={busy} aria-label={"갤러리 사진 " + (index + 1)}
            onClick={() => void save(() => apiClient.put(endpoint + "/images/" + slot, { mediaId: block.mediaId, revision: state.profile.revision }))}>
            <PrivateImage id={block.mediaId!} inline/>
          </button>)}
        </div> : <p>사진 보관함이 비어 있습니다.</p>)}
      </div>
    </WorkLogModal>}
  </LogScopeContext.Provider>;
}
