import { apiClient } from "./client";
import type { WorkRecordActionInput, WorkRecordDto, WorkRecordInput, WorkRecordReadDto } from "./types";

const changeEvent = "pos:work-records-changed";

export function notifyWorkRecordsChanged() {
  if (typeof window === "undefined") return;
  window.dispatchEvent(new window.Event(changeEvent));
  if (typeof window.BroadcastChannel === "function") {
    try {
      const channel = new window.BroadcastChannel(changeEvent);
      channel.postMessage("refresh");
      channel.close();
    } catch {
      // Same-tab and visibility refresh still work when cross-tab messaging is unavailable.
    }
  }
}

export function subscribeWorkRecords(refresh: () => void) {
  window.addEventListener(changeEvent, refresh);
  const channel = typeof window.BroadcastChannel === "function" ? new window.BroadcastChannel(changeEvent) : null;
  if (channel) channel.onmessage = event => { if (event.data === "refresh") refresh(); };
  return () => {
    channel?.close();
    window.removeEventListener(changeEvent, refresh);
  };
}

export function listWorkRecords(from: string, to: string, includeCalendarActuals: true): Promise<WorkRecordReadDto[]>;
export function listWorkRecords(from: string, to: string): Promise<WorkRecordDto[]>;
export function listWorkRecords(from: string, to: string, includeCalendarActuals = false): Promise<WorkRecordReadDto[]> {
  const params = new URLSearchParams({ from, to });
  if (includeCalendarActuals) params.set("includeCalendarActuals", "true");
  return apiClient.get<WorkRecordReadDto[]>(`/api/work-records?${params.toString()}`);
}

// 204 No Content (no record for this date) resolves to null.
export function getWorkRecord(date: string, includeCalendarActuals: true): Promise<WorkRecordReadDto | null>;
export function getWorkRecord(date: string): Promise<WorkRecordDto | null>;
export async function getWorkRecord(date: string, includeCalendarActuals = false): Promise<WorkRecordReadDto | null> {
  const suffix = includeCalendarActuals ? "?includeCalendarActuals=true" : "";
  return (await apiClient.get<WorkRecordReadDto | undefined>(`/api/work-records/${date}${suffix}`)) ?? null;
}

async function changed(request: Promise<WorkRecordDto>): Promise<WorkRecordDto> {
  const result = await request;
  notifyWorkRecordsChanged();
  return result;
}

export function upsertWorkRecord(date: string, input: WorkRecordInput): Promise<WorkRecordDto> {
  return changed(apiClient.put<WorkRecordDto>(`/api/work-records/${date}`, input));
}

export function clockIn(date: string, input: WorkRecordActionInput): Promise<WorkRecordDto> {
  return changed(apiClient.post<WorkRecordDto>(`/api/work-records/${date}/clock-in`, input));
}

export function clockOut(date: string, input: WorkRecordActionInput): Promise<WorkRecordDto> {
  return changed(apiClient.post<WorkRecordDto>(`/api/work-records/${date}/clock-out`, input));
}

export function clearClockTimes(date: string, input: WorkRecordActionInput): Promise<WorkRecordDto> {
  return changed(apiClient.post<WorkRecordDto>(`/api/work-records/${date}/clock-times/clear`, input));
}

// 결근 정정 — only eligible when the record's current status is ABSENT.
export function correctAbsence(date: string, input: WorkRecordInput): Promise<WorkRecordDto> {
  return changed(apiClient.post<WorkRecordDto>(`/api/work-records/${date}/absence-correction`, input));
}
