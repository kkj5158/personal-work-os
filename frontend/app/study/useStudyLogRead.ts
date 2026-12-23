"use client";

import { useEffect, useEffectEvent, useState } from "react";

type Result<T> = { data: T; failed?: never } | { data?: never; failed: true };

// The parent is keyed by account. Each response is cached only under its own range.
export function useStudyLogRead<T>(key: string, generation: number, read: (active: () => boolean) => Promise<T>) {
  const [results, setResults] = useState(() => new Map<string, Result<T>>());
  const [attempt, setAttempt] = useState(0);
  const request = useEffectEvent(read);
  useEffect(() => {
    if (!key) return;
    let active = true;
    const save = (result: Result<T>) => {
      if (!active) return;
      setResults(previous => {
        const next = new Map(previous);
        next.delete(key);
        next.set(key, result);
        if (next.size > 12) next.delete(next.keys().next().value!);
        return next;
      });
    };
    request(() => active).then(data => save({ data }), () => save({ failed: true }));
    return () => { active = false; };
  }, [key, generation, attempt]);
  const result = key ? results.get(key) : undefined;
  return {
    data: result?.data,
    failed: result?.failed,
    retry: () => {
      setResults(previous => {
        const next = new Map(previous);
        next.delete(key);
        return next;
      });
      setAttempt(value => value + 1);
    },
  };
}
