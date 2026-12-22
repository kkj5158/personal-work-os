"use client";
import { useCallback, useEffect, useSyncExternalStore } from "react";
import { type AccountBalance, type Kind } from "@/lib/money/model";
import { EMPTY, resourceKey } from "@/lib/money/cache";
import { useMoneyCache } from "./MoneyDataProvider";
export function useMoneyData<T>(path: string | null, options?: { autoRefresh?: boolean }) {
  const autoRefresh = options?.autoRefresh !== false;
  const cache = useMoneyCache(), key = path ? resourceKey(path) : null;
  const subscribe = useCallback((fn: () => void) => key ? cache.subscribe(key, fn) : () => {}, [cache, key]);
  const snapshot = useCallback(() => key ? cache.snapshot(key) : EMPTY, [cache, key]);
  const result = useSyncExternalStore(subscribe, snapshot, () => EMPTY);
  useEffect(() => { if (key) void cache.load(key).catch(() => {}); }, [cache, key]);
  useEffect(() => {
    if (!key) return;
    if (!result.loading && !result.error && !result.expiresAt) void cache.load(key).catch(() => {});
    const expire = () => cache.expire(key);
    // Work calendars revalidate on explicit mutations or foreground return.
    // Their data does not change merely because a 30-second timer elapsed.
    const timer = autoRefresh && result.expiresAt ? window.setTimeout(expire, Math.max(0, result.expiresAt - Date.now())) : null;
    window.addEventListener("focus", expire);
    document.addEventListener("visibilitychange", expire);
    return () => { if (timer !== null) window.clearTimeout(timer); window.removeEventListener("focus", expire); document.removeEventListener("visibilitychange", expire); };
  }, [cache, key, result, autoRefresh]);
  return { data: result.data as T | null, error: result.error, loading: !!key && (result.loading || (!result.expiresAt && !result.error)), lastSuccessAt: result.lastSuccessAt, refreshing: result.loading && result.data !== null };
}
export function LoadState({
  error,
  loading,
  lastSuccessAt,
  hideLastChecked = false,
}: {
  error: string;
  loading: boolean;
  lastSuccessAt?:number|null;
  hideLastChecked?: boolean;
}) {
  if (hideLastChecked && !error && !loading) return null;
  return <div className={"money-read-status "+(error?"money-error":"")} role={error?"alert":"status"} aria-live="polite">{error?(lastSuccessAt?"갱신하지 못했습니다. 이전 자료를 표시합니다. · ":"")+error:loading?(lastSuccessAt?"이전 자료를 유지하며 갱신 중…":"불러오는 중…"):""}{!hideLastChecked&&lastSuccessAt&&!loading&&<> · 마지막 조회 {new Date(lastSuccessAt).toLocaleString("ko-KR")}</>}</div>;
}
export type BookFields = {
  currency?: string;
  title: string;
  memo: string | null;
  categoryId: string | null;
  amount: number;
  accountId: string;
  counterpartyText: string | null;
  occurredAt: string;
  excluded: boolean;
};
export type BookRow = BookFields & {
  occurrencePrecision?: "SECOND" | "DAY";
  financialType?: string;
  interpretationStatus?: "PROVISIONAL" | "CONFIRMED";
  sourceRawEventIds?: string[];
  classificationVersion?:number;classificationOrigin?:string|null;classificationEventId?:string|null;directProtected?:boolean;futureReferenceExcluded?:boolean;classificationJobStatus?:string|null;classificationJobResult?:string|null;
  projectionVersion: number; ruleDefaults: Partial<BookFields>; ruleEvidence: Record<string,{ruleId:string;version:number}>;
  id: string;
  type: Kind;
  version: number;
  transactionVersion: number;
  overrides: Partial<BookFields>;
  source: BookFields;
  refundOf: string | null;
  originalCategoryId?: string | null;
};
export type BookPage = {
  items: BookRow[];
  total: number;
  summary: { total: number | null; count: number };
  currencies?: string[];
  hasMixedCurrencies?: boolean;
  analyticsUnavailable?: boolean;
  composition: {
    categoryId: string | null;
    counterpartyText: string | null;
    amount: number;
    count: number;
  }[];
  trend: { day: string; amount: number }[];
};
export type Loan = {
  id: string;
  name: string;
  lender: string;
  type: string;
  originalPrincipal: number | null;
  remainingPrincipal: number;
  facilityLimit?: number | null;
  usedPrincipal?: number | null;
  utilizationAsOf?: string | null;
  linkedFactCount?: number;
  unresolvedAllocationCount?: number;
  latestConfirmedRepayment?: { occurredAt: string; amount: number } | null;
  interestRate: number | null;
  monthlyPayment: number | null;
  paymentDay: number | null;
  nextDueDate: string | null;
  paymentAccountId: string | null;
  startDate: string | null;
  maturityDate: string | null;
  status: "ACTIVE" | "COMPLETED" | "PAUSED" | "INACTIVE";
  memo: string | null;
  version: number;
  updatedAt: string;
};
export type OverviewData = {
  from: string;
  to: string;
  kpis: {
    income: number;
    consumption: number;
    savings: number;
    assets: number;
    loans: number;
    netWorth: number;
    loanPrincipal: number;
    unresolvedLoanPayments: number;
  };
  relationships: FlowSummary[];
  balances: AccountBalance[];
  balanceAsOf: string;
  balanceBasis: string;
  loanBasis: string;
  loanAsOf: string | null;
  unverifiedBalances: number;
  flow: {
    type: Kind;
    fromAccountId: string | null;
    toAccountId: string | null;
    counterpartyText: string | null;
    meaning: string;
    net: number;
    gross: number;
    count: number;
  }[];
  composition: {
    type: Kind;
    categoryId: string | null;
    counterpartyText: string | null;
    toAccountId: string | null;
    income: number;
    consumption: number;
    savings: number;
  }[];
  trend: {
    day: string;
    income: number;
    consumption: number;
    savings: number;
  }[];
};

export type FlowSummary = { relation: string; net: number; gross: number; count: number; average: number };
