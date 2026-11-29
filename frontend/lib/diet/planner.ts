import { apiClient } from "@/lib/api/client";

export type PlannerGoal = {
  id: string;
  title: string;
  startDate: string;
  endDate: string;
  targetWeight: number | null;
  strategy: string;
  color: string;
  revision: number;
  source: "GOAL" | "CHALLENGE" | "SHARED_GOAL" | "MILESTONE";
};
export const plannerPath = "/api/diet/planner/goals";
export const plannerApi = {
  list: (signal?: AbortSignal) => apiClient.get<PlannerGoal[]>(plannerPath, signal),
  save: ({ id, title, startDate, endDate, targetWeight, strategy, color, revision }: PlannerGoal) =>
    apiClient.put<PlannerGoal>(plannerPath + "/" + id, { title, startDate, endDate, targetWeight, strategy, color, revision }),
  archive: (goal: PlannerGoal) => apiClient.post<void>(plannerPath + "/" + goal.id + "/archive", { revision: goal.revision }),
};
