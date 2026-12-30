import { useCallback, useEffect, useRef, useState } from "react";
import { callCommand, normalizeAppError } from "./api";
export type SyncProvider = "github" | "onedrive" | "webdav" | "supabase";
export type ConflictMode = "ask" | "manual" | "automatic";
export interface SyncResume { id: string; noticeId?: string; versionId: string; title: string; positionMs: number; updatedMs: number; deviceName: string }
export interface SyncDetails { summary: { kind: string; label: string; total: number; received: number; pending: number }[];
  pendingItems: { key: string; label: string; kind: string; reason: string }[] }
export interface DeviceSyncStatus { provider: SyncProvider; configured: boolean; connected: boolean; records: number; pending: number;
  lastSync: string | null; autoError?: string; metadataPending?: number; metadataError?: string; phase?: string;
  details?: SyncDetails; resume?: SyncResume | null;
  conflictMode?: ConflictMode; conflictPrompt?: string | null;
  autoPolicy: {
    foreground: boolean; periodic: boolean; intervalMinutes: number;
    positionIntervalMinutes: number; peerIntervalSeconds: number;
  };
  conflicts: { key: string; label: string; choices: { device: string; seq: number; value: unknown }[] }[] }
// Share completed actions between settings and the app shell. A poll that
// started before a decision must never bring its prompt back.
const listeners = new Set<(status: DeviceSyncStatus) => void>();
let revision = 0;
export async function syncRequest(action: string, input: unknown = null, provider?: SyncProvider) {
  const result = await callCommand<DeviceSyncStatus>("device_sync_command", { action, input, provider });
  if (action !== "status") {
    revision++;
    for (const notify of listeners) notify(result);
  }
  return result;
}
export function useDeviceSyncStatus(active = true) {
  const [status, setStatus] = useState<DeviceSyncStatus>();
  const [error, setError] = useState("");
  const [ready, setReady] = useState(false);
  const running = useRef<symbol | null>(null);
  const refresh = useCallback(async () => {
    if (running.current || document.hidden) return;
    const request = Symbol();
    running.current = request;
    const start = revision;
    try {
      const value = await syncRequest("status");
      if (running.current === request && revision === start) { setStatus(value); setError(""); }
    } catch(e) {
      if (running.current === request && revision === start) setError(normalizeAppError(e).message);
    } finally {
      if (running.current === request) { running.current = null; setReady(true); }
    }
  }, []);
  useEffect(() => {
    // Keep the form mounted, but don't reuse switch values or in-flight reads
    // from a previous visit to this category.
    if (!active) { setReady(false); return; }
    const notify = (value: DeviceSyncStatus) => { setStatus(value); setError(""); setReady(true); };
    listeners.add(notify);
    void refresh();
    const timer = window.setInterval(() => void refresh(), 4000);
    const visible = () => { if (!document.hidden) void refresh(); };
    document.addEventListener("visibilitychange", visible);
    return () => { listeners.delete(notify); running.current = null; window.clearInterval(timer); document.removeEventListener("visibilitychange",visible); };
  }, [active, refresh]);
  return { status, error, refresh, ready };
}
