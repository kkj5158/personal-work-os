import { useEffect, useState } from "react";

export type WorkQuery<T> =
  | { state: "loading" }
  | { state: "error" }
  | { state: "ready"; value: T };

export function useWorkJournalQuery<T>(key: string, revision: number, load: (key: string) => Promise<T>) {
  const [result, setResult] = useState<{ key: string; query: WorkQuery<T> }>();
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    let active = true;
    void load(key).then(
      value => { if (active) setResult({ key, query: { state: "ready", value } }); },
      () => { if (active) setResult({ key, query: { state: "error" } }); },
    );
    return () => { active = false; };
  }, [key, revision, attempt, load]);

  const query: WorkQuery<T> = result?.key === key ? result.query : { state: "loading" };
  return { query, retry: () => {
    setResult({ key, query: { state: "loading" } });
    setAttempt(value => value + 1);
  }};
}
