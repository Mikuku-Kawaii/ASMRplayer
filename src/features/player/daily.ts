import { callCommand } from "../../lib/api";

export interface DailyOptions { enabled: boolean; count: number; explore: number; offline: boolean }
export interface DailyPick {
  key: string; title: string; voices: string[]; circle: string; tags: string[];
  favorite: boolean; cover?: string; score?: number; why: string; workId?: string; sourceId?: string;
}
export interface DailyFeed { scope: string; day: number; offline: boolean; items: DailyPick[] }
export interface DailyPreferences {
  options: DailyOptions; tags: string[];
  feedback: { item: DailyPick; kind: string; value: string }[];
}
export function daily<T>(action: string, input: object = {}) {
  return callCommand<T>("daily_command", { action, input });
}
export function today(now = new Date()) {
  return Date.UTC(now.getFullYear(), now.getMonth(), now.getDate() - Number(now.getHours() < 6)) / 86400000;
}
export const dailyId = "virtual:daily";
export const dayString = (day: number) => new Date(day * 86400000).toISOString().slice(0, 10);
