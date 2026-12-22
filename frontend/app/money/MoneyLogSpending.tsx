"use client";

import { Fragment, useEffect, useState } from "react";
import { ChevronLeft, ChevronRight } from "lucide-react";
import { type Category, seoul, won } from "@/lib/money/model";
import { compositionPath } from "@/lib/money/monthly";
import {
  nextSeoulMidnight, shiftSpendingDay, spendingDates, spendingDateValid, spendingDelta,
  spendingShare, spendingToday, spendingTotal, type SpendingRange,
} from "@/lib/money/logSpending";
import { useMoneyCache } from "./MoneyDataProvider";
import { useMoneyData } from "./MoneyWebData";

type Mode = "day" | "current" | "previous";
type Total = ReturnType<typeof spendingTotal>;
type DayPage = {
  total: number;
  items: {
    id: string; amount: number; categoryId: string | null;
    occurredAt: string; occurrencePrecision: "SECOND" | "DAY";
    title: string | null; counterpartyText: string | null;
  }[];
};

const pageSize = 50;
const weekday = new Intl.DateTimeFormat("ko-KR", { weekday: "short", timeZone: "UTC" });
const percent = new Intl.NumberFormat("ko-KR", { style: "percent", maximumFractionDigits: 1 });
const shortDate = (date: string) => date.slice(5).replace("-", ".");
const dateRange = (from: string, to: string) => from === to ? from : `${from} ~ ${to}`;
const signed = (amount: number) => (amount > 0 ? "+" : "") + won(amount);
const amountLabel = (total: Total) => total.amount === null ? "자료 없음" : won(total.amount);

function useSeoulToday() {
  const [today, setToday] = useState(spendingToday);
  useEffect(() => {
    let timer: number;
    const update = () => {
      window.clearTimeout(timer);
      const now = Date.now();
      setToday(spendingToday(now));
      timer = window.setTimeout(update, nextSeoulMidnight(now) - now + 25);
    };
    update();
    window.addEventListener("focus", update);
    window.addEventListener("pageshow", update);
    document.addEventListener("visibilitychange", update);
    return () => {
      window.clearTimeout(timer);
      window.removeEventListener("focus", update);
      window.removeEventListener("pageshow", update);
      document.removeEventListener("visibilitychange", update);
    };
  }, []);
  return today;
}

export function MoneyLogSpending() {
  const today = useSeoulToday();
  const [selection, setSelection] = useState<string | null>(null);
  const [mode, setMode] = useState<Mode>("day");
  const [expanded, setExpanded] = useState(false);
  const date = selection && selection <= today ? selection : today;
  const dates = spendingDates(date, today);
  const path = "/v4/consumption-days?" + new URLSearchParams({ from: dates.previous[0], to: dates.end });
  const range = useMoneyData<SpendingRange>(path, { autoRefresh: false });
  const categoryQuery = useMoneyData<Category[]>("/categories", { autoRefresh: false });
  const cache = useMoneyCache();
  const data = new Map(range.data?.days.map(day => [day.date, day]));
  const todayWeek = dates.current.includes(today);
  const day = spendingTotal([date], data);
  const current = spendingTotal(dates.elapsed, data);
  const previous = spendingTotal(dates.previous, data);
  const matching = spendingTotal(dates.matching, data);
  const dayDelta = spendingDelta(day, spendingTotal([shiftSpendingDay(date, -1)], data));
  const weekDelta = spendingDelta(current, matching);
  const cards = [
    { mode: "day", label: date === today ? "오늘 소비" : "선택일 소비", total: day, period: date },
    { mode: "current", label: todayWeek ? "이번 주 누적" : "선택 주 전체", total: current, period: dateRange(dates.current[0], dates.end) },
    { mode: "previous", label: "지난주 전체", total: previous, period: dateRange(dates.previous[0], dates.previous[6]) },
  ] as const;
  const shown = cards.find(card => card.mode === mode)!;
  const categoryName = (id: string | null) => id === null ? "미분류" :
    categoryQuery.data?.find(category => category.id === id)?.name ?? "분류 이름 확인 불가";
  const chooseDay = (next: string) => {
    if (!spendingDateValid(next) || next > today) return;
    setSelection(next === today ? null : next);
    setMode("day");
  };
  const chooseCard = (next: Mode) => {
    setMode(next);
    setExpanded(true);
  };
  const points = dates.current.map((value, index) => ({
    label: weekday.format(new Date(value)),
    current: { date: value, total: spendingTotal([value], data) },
    previous: { date: dates.previous[index], total: spendingTotal([dates.previous[index]], data) },
  }));
  const maxBar = Math.max(1, ...points.flatMap(point =>
    [Math.abs(point.current.total.amount ?? 0), Math.abs(point.previous.total.amount ?? 0)]));
  const loadingMessage = range.loading ? "조회 중" : "조회 불가";

  return <aside className="money-log-spending" aria-labelledby="money-log-spending-title">
    <header className="money-log-spending-header">
      <h2 id="money-log-spending-title">소비 흐름</h2>
      <div className="money-log-date-tools">
        <button type="button" aria-label="이전 날" onClick={() => chooseDay(shiftSpendingDay(date, -1))}><ChevronLeft size={16}/></button>
        <input type="date" aria-label="소비 기준일" value={date} max={today} onChange={event => chooseDay(event.target.value)} />
        <button type="button" aria-label="다음 날" disabled={date === today} onClick={() => chooseDay(shiftSpendingDay(date, 1))}><ChevronRight size={16}/></button>
        <button type="button" onClick={() => chooseDay(today)}>오늘</button>
      </div>
    </header>
    <div className="money-log-totals" aria-label="소비 합계">
      {cards.map(card => <button key={card.mode} type="button" aria-pressed={mode === card.mode} onClick={() => chooseCard(card.mode)}>
        <span>{card.label}</span>
        <strong>{range.data ? amountLabel(card.total) : loadingMessage}</strong>
        <small aria-label={card.period}>{shortDate(card.mode === "previous" ? dates.previous[0] : card.mode === "current" ? dates.current[0] : date)}
          {card.mode !== "day" && <> ~ {shortDate(card.mode === "current" ? dates.end : dates.previous[6])}</>}
        </small>
        {card.total.amount !== null && !card.total.complete && <small>일부 자료</small>}
      </button>)}
    </div>
    {range.error && <div className="money-log-status" role="alert">
      <span>{range.data ? "소비 갱신 실패 · 마지막 조회 값" : "소비 합계를 불러오지 못했습니다."}</span>
      <button type="button" onClick={() => cache.invalidate(key => key === path || key.startsWith("/v4/consumption-days?"))}>다시 조회</button>
    </div>}
    {range.loading && <p className="money-log-status" role="status">{range.data ? "소비 갱신 중…" : "소비 조회 중…"}</p>}
    <button type="button" className="money-log-expand" aria-expanded={expanded} aria-controls="money-log-spending-details" onClick={() => setExpanded(value => !value)}>
      {expanded ? "소비 상세 접기" : "소비 상세 펼치기"}
    </button>
    <div id="money-log-spending-details" className="money-log-spending-details" data-expanded={expanded}>
      <div className="money-log-comparison">
        <span>직전 주 {points[0].label}~{points[dates.elapsed.length - 1].label} <strong>{range.data ? amountLabel(matching) : "—"}</strong></span>
        <span>같은 요일까지 <strong>{weekDelta === null ? "비교 불가" : signed(weekDelta)}</strong></span>
      </div>
      <section className="money-log-compare" aria-label="주간 소비 비교">
        <h3>요일별 소비</h3>
        <div className="money-log-week-tools">
          <button type="button" aria-label="이전 주" onClick={() => chooseDay(shiftSpendingDay(date, -7))}><ChevronLeft size={16}/></button>
          <strong>{shortDate(dates.current[0])} ~ {shortDate(dates.current[6])}</strong>
          <button type="button" aria-label="다음 주" disabled={todayWeek}
            onClick={() => chooseDay([shiftSpendingDay(date, 7), today].sort()[0])}><ChevronRight size={16}/></button>
        </div>
        <div className="money-log-chart-key"><span>선택 주</span><span>직전 주</span></div>
        <div className="money-log-chart">
          {points.map(point => <div className="money-log-chart-day" key={point.current.date}>
            <span>{point.label}</span>
            {([point.current, point.previous] as const).map(({ date: pointDate, total }, index) => {
              const future = pointDate > today;
              const unavailable = range.data ? "자료 없음" : loadingMessage;
              const label = future ? "미래" : total.amount === null ? unavailable : won(total.amount);
              const name = `${index === 0 ? "선택 주" : "직전 주"} ${pointDate} ${label}${total.amount !== null && !total.complete ? " 일부 자료" : ""}`;
              return <Fragment key={pointDate}>
                <button className="money-log-bar" type="button" tabIndex={-1} disabled={future}
                  aria-label={`막대 · ${name}`} onClick={() => chooseDay(pointDate)}
                  data-series={index} data-negative={(total.amount ?? 0) < 0}>
                  <i aria-hidden style={{ height: `${Math.abs(total.amount ?? 0) / maxBar * 100}%` }}/>
                </button>
                <button className="money-log-chart-value" type="button" disabled={future}
                  aria-label={name} aria-pressed={pointDate === date} onClick={() => chooseDay(pointDate)} data-series={index}>
                  {label}{total.amount !== null && !total.complete && <small>일부</small>}
                </button>
              </Fragment>;
            })}
          </div>)}
        </div>
        <p className="money-log-average">하루 평균 <strong>{current.complete && current.amount !== null ? won(Math.round(current.amount / dates.elapsed.length)) : "계산 불가"}</strong>
          <span> · {dates.elapsed.length}일 기준</span></p>
      </section>
      <section className="money-log-detail" aria-label={mode === "day" ? "일별 소비 거래" : "주간 소비 카테고리"}>
        <div className="money-log-detail-heading">
          <h3>{mode === "day" ? "소비 내역" : "카테고리별 소비"}</h3>
          {mode !== "day" && <button type="button" onClick={() => setMode("day")}>일별 내역</button>}
        </div>
        <p className="money-log-detail-period">{shown.period}</p>
        {mode === "day" && <p className="money-log-detail-period">전날 대비 <strong>{dayDelta === null ? "비교 불가" : signed(dayDelta)}</strong></p>}
        {shown.total.unresolvedCount > 0 && <p className="money-log-status">집계 제외 · 분류 또는 추적 확인 {shown.total.unresolvedCount}건</p>}
        {categoryQuery.error && <p className="money-log-status">분류 이름 조회 실패 <button type="button" onClick={() => cache.invalidate(key => key === "/categories")}>다시 조회</button></p>}
        {mode === "day" ? <SpendingDayRows key={date} date={date} categoryName={categoryName} coverage={data.get(date)?.coverage}/> :
          shown.total.categories.length > 0 ? <ul className="money-log-lines">{shown.total.categories.map(category => {
            const share = spendingShare(category.amount, shown.total.amount, shown.total.complete);
            return <li key={category.categoryId ?? "uncategorized"}>
              <span>{categoryName(category.categoryId)}</span>
              <strong>{won(category.amount)}</strong>
              <small>{share === null ? "비중 —" : percent.format(share)}</small>
            </li>;
          })}</ul> : <p className="money-log-status">{range.data ? shown.total.amount === null ? "집계 자료가 없습니다." : "소비 내역이 없습니다." : loadingMessage}</p>}
      </section>
    </div>
  </aside>;
}

function SpendingDayRows({ date, categoryName, coverage }: {
  date: string;
  categoryName: (id: string | null) => string;
  coverage?: SpendingRange["days"][number]["coverage"];
}) {
  const cache = useMoneyCache();
  const [offset, setOffset] = useState(0);
  const path = compositionPath("contributions", date, date, null, { bucket: "E", limit: String(pageSize), offset: String(offset) });
  const page = useMoneyData<DayPage>(path, { autoRefresh: false });
  return <>
    {page.error && <p className="money-log-status" role="alert">
      {page.data ? "거래 갱신 실패 · 마지막 조회 값" : "거래를 불러오지 못했습니다."}
      <button type="button" onClick={() => cache.invalidate(key => key.startsWith("/v4/contributions?"))}>다시 조회</button>
    </p>}
    {page.loading && <p className="money-log-status" role="status">거래 조회 중…</p>}
    {page.data && <>
      <ul className="money-log-lines">
        {page.data.items.map(row => <li key={row.id}>
          <div>
            <span>{row.counterpartyText || row.title || "제목 없음"}</span>
            <small>{categoryName(row.categoryId)}{row.occurrencePrecision === "SECOND" && <> · <time dateTime={row.occurredAt}>{seoul(row.occurredAt).slice(11, 16)}</time></>}</small>
          </div>
          <strong>{won(row.amount)}</strong>
        </li>)}
      </ul>
      {page.data.items.length === 0 && <p className="money-log-status">
        {offset ? "이 페이지에 남은 거래가 없습니다." : coverage === "AVAILABLE" ? "소비 내역이 없습니다." : "확인된 소비 내역이 없습니다."}
      </p>}
    </>}
    {(offset > 0 || (page.data?.total ?? 0) > pageSize) && <div className="money-log-pagination">
      <button type="button" disabled={offset === 0} onClick={() => setOffset(value => value - pageSize)}>이전 페이지</button>
      <button type="button" disabled={page.loading || offset + pageSize >= (page.data?.total ?? 0)} onClick={() => setOffset(value => value + pageSize)}>다음 페이지</button>
    </div>}
  </>;
}
