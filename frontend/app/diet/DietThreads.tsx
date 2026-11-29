"use client";

import { createContext, useContext, useEffect, useState, type ReactNode } from "react";
import { apiClient } from "@/lib/api/client";
import type { Post } from "@/lib/log/api";
import { Modal, PrivateImage } from "../blog/LogMedia";

type Connection = { enabled: boolean; accountId: string | null; username: string | null; reauthorize: boolean };
type Publication = { status: string; username: string | null; publishedAt: string | null; permalink: string | null; receiptPending: boolean };
type Intent = { owner: string; profile: string; text: string; images: string[]; privatePost: () => Promise<Post | null> };
type ThreadsControls = { connected: boolean; open: (intent: Intent) => void; latest: Record<string, Publication> };
const Context = createContext<ThreadsControls | null>(null);
export const useDietThreads = () => useContext(Context);
const endpoint = "/api/diet/threads";
const path = (profile: string, post: string) => endpoint + "/publications/" + profile + "/" + post;
const states: Record<string, string> = {
  NONE: "발행 기록 없음", PREPARING: "Threads 자료 준비 중", READY: "Threads 처리 중",
  SUBMITTING: "Threads 응답 확인 중", UNCERTAIN: "발행 결과 확인 필요", PUBLISHED: "Threads 발행됨", FAILED: "Threads 발행 실패",
};

export function DietThreadsProvider({ children }: { children: ReactNode }) {
  const [account, setAccount] = useState<Connection | null>(null);
  const [latest, setLatest] = useState<Record<string, Publication>>({});
  const [intent, setIntent] = useState<Intent | null>(null);
  const [text, setText] = useState("");
  const [images, setImages] = useState<string[]>([]);
  const [confirmed, setConfirmed] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const connected = !!(account?.enabled && account.accountId && !account.reauthorize);

  useEffect(() => {
    let live = true;
    const url = new URL(window.location.href);
    const code = url.searchParams.get("code");
    const state = url.searchParams.get("state");
    const failed = url.searchParams.has("error");
    if (code || state || failed) {
      for (const name of ["code", "state", "error", "error_reason", "error_description"]) url.searchParams.delete(name);
      window.history.replaceState(window.history.state, "", url.pathname + url.search);
    }
    const result = code && state ? apiClient.post<Connection>(endpoint + "/callback", { state, code })
      : apiClient.get<Connection>(endpoint + "/account");
    result.then(next => {
      if (live) {
        setAccount(next);
        if (failed) setError("Threads 연결이 종료되었습니다.");
      }
    }).catch(error => {
      if (live) setError(error.message);
    });
    return () => { live = false; };
  }, []);

  function open(next: Intent) {
    setError("");
    setText(next.text);
    setImages([]);
    setConfirmed(false);
    setIntent(next);
  }

  async function start() {
    setBusy(true);
    setError("");
    try {
      const { url } = await apiClient.post<{ url: string }>(endpoint + "/authorize", {});
      window.location.assign(url);
    } catch (error) {
      setError(error instanceof Error ? error.message : "Threads를 연결하지 못했습니다.");
      setBusy(false);
    }
  }

  async function disconnect() {
    setBusy(true);
    try {
      await apiClient.post(endpoint + "/disconnect", {});
      setAccount(await apiClient.get<Connection>(endpoint + "/account"));
    } catch (error) {
      setError(error instanceof Error ? error.message : "연결을 해제하지 못했습니다.");
    } finally {
      setBusy(false);
    }
  }

  async function send() {
    if (!intent || !account?.accountId || !confirmed || busy) return;
    setBusy(true);
    setError("");
    let saved = false;
    try {
      const post = await intent.privatePost();
      if (!post) {
        setError("개인 기록을 저장하지 못했습니다. 작성기의 저장 상태를 확인하세요.");
        return;
      }
      saved = true;
      const address = path(intent.profile, post.id);
      const result = await apiClient.post<Publication>(address, {
        accountId: account.accountId, postRevision: post.revision, text, images, confirmed: true,
      });
      setLatest(current => ({ ...current, [post.id]: result }));
      setNotice(states[result.status]);
      setIntent(null);
      if (result.status === "READY") {
        for (let attempt = 0; attempt < 8; attempt++) {
          await new Promise(resolve => setTimeout(resolve, 3500));
          const updated = await apiClient.post<Publication>(address + "/advance", {});
          setLatest(current => ({ ...current, [post.id]: updated }));
          setNotice(states[updated.status]);
          if (updated.status !== "READY") break;
        }
      }
    } catch (error) {
      const message = error instanceof Error ? error.message : "Threads 발행 상태를 확인하지 못했습니다.";
      if (saved) { setIntent(null); setNotice("개인 기록 저장됨 · " + message); }
      else setError(message);
    } finally {
      setBusy(false);
    }
  }

  return <Context.Provider value={{ connected, open, latest }}>
    <div className="diet-toolbar" aria-label="Threads 연결">
      {account?.enabled ? <>
        <span>{account.username ? "@" + account.username : "Threads 연결 필요"}</span>
        {(!connected || account.reauthorize) && <button disabled={busy} onClick={() => void start()}>{account.username ? "다시 연결" : "Threads 연결"}</button>}
        {account.accountId && <button disabled={busy} onClick={() => void disconnect()}>연결 해제</button>}
      </> : account && <small>Threads 발행 비활성</small>}
      {!intent && error && <span role="alert">{error}</span>}
      {notice && <span role="status">{notice}</span>}
    </div>
    {children}
    {intent && <div className="pos-log"><Modal title="Threads 공개 발행 확인" close={() => { if (!busy) setIntent(null); }}>
      <form className="dialog-inside diet-form" onSubmit={event => { event.preventDefault(); void send(); }}>
        <h2>Threads 공개 발행 확인</h2>
        <p>발행 계정 @{account?.username}</p>
        <label>공개 문구<textarea value={text} rows={5} maxLength={500} onChange={event => setText(event.target.value)}/></label>
        {intent.images.length > 0 && <div className="diet-threads-photos">
          {intent.images.map((id, index) => <label key={id}>
            <PrivateImage owner={intent.owner} profile={intent.profile} id={id} alt={"첨부 " + (index + 1)}/>
            <span><input type="checkbox" checked={images.includes(id)} disabled={busy}
              onChange={event => setImages(current => event.target.checked ? [...current, id] : current.filter(value => value !== id))}/> 사진 {index + 1} 공개</span>
          </label>)}
        </div>}
        <label className="diet-inline"><input type="checkbox" checked={confirmed} required
          onChange={event => setConfirmed(event.target.checked)}/> 이 계정에 문구와 선택한 사진을 공개합니다.</label>
        {error && <p role="alert">{error}</p>}
        <button className="primary" disabled={busy || !confirmed || (!text.trim() && !images.length)}>공개 발행</button>
        <button type="button" disabled={busy} onClick={() => setIntent(null)}>취소</button>
      </form>
    </Modal></div>}
  </Context.Provider>;
}

export function ThreadsPostControl({ owner, profile, post }: { owner: string; profile: string; post: Post }) {
  const threads = useDietThreads();
  const [previous, setPrevious] = useState<Publication | null>(null);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const address = path(profile, post.id);
  const connected = threads?.connected === true;
  const result = previous ?? threads?.latest[post.id];
  useEffect(() => {
    if (!connected) return;
    const controller = new AbortController();
    apiClient.get<Publication>(address, controller.signal).then(value => {
      if (!controller.signal.aborted && value.status !== "NONE") setPrevious(value);
    }).catch(() => {});
    return () => controller.abort();
  }, [address, connected]);
  if (!threads || !connected || post.archived) return null;

  async function check() {
    setBusy(true);
    try {
      setPrevious(await apiClient.post<Publication>(address + "/advance", {}));
      setError("");
    } catch (error) {
      setError(error instanceof Error ? error.message : "Threads 상태를 확인하지 못했습니다.");
    } finally { setBusy(false); }
  }

  return <div className="diet-threads-post">
    {result && <span>{states[result.status]} {result.username && "@" + result.username} {result.publishedAt &&
      new Date(result.publishedAt).toLocaleString("ko-KR", { timeZone: "Asia/Seoul" })}</span>}
    {result?.permalink && <a href={result.permalink} target="_blank" rel="noopener noreferrer">Threads에서 보기</a>}
    {(!result || ["NONE", "FAILED", "PREPARING"].includes(result.status)) && <button className="btn-quiet" onClick={() => {
      setPrevious(null);
      threads.open({ owner, profile, text: post.text, images: post.images, privatePost: async () => post });
    }}>{result?.status === "FAILED" ? "Threads 발행 재시도" : "Threads에 발행"}</button>}
    {result && (["READY", "SUBMITTING", "UNCERTAIN"].includes(result.status) || result.receiptPending) &&
      <button className="btn-quiet" disabled={busy} onClick={() => void check()}>Threads 상태 확인</button>}
    {error && <span role="alert">{error}</span>}
  </div>;
}
