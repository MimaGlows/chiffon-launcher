import { invoke } from "@tauri-apps/api/core";
import { listen, type UnlistenFn } from "@tauri-apps/api/event";
import { create } from "zustand";

export type LifecycleState =
  | "STOPPED"
  | "STARTING"
  | "READY"
  | "RESTARTING"
  | "CRASHED";

export interface LifecycleSnapshot {
  state: LifecycleState;
  pid: number | null;
  restart_count: number;
  max_restarts: number;
  data_dir: string | null;
  data_dir_mode: string | null;
  last_error: string | null;
  active_task_count: number;
}

export interface RpcError {
  code: string;
  message: string;
  retryable: boolean;
  details?: Record<string, unknown> | null;
}

export interface StageRecord {
  stage_id: string;
  type: string;
  state: "IDLE" | "SYNCING" | "ERROR" | string;
  last_error: RpcError | null;
  display_name: string;
  pack_id: string;
  release_url: string;
  stage_url: string | null;
  public_key: string;
  public_key_fingerprint: string;
  mc_version: string | null;
  loader: string | null;
  loader_version: string | null;
  last_known_version: string | null;
  last_synced_version: string | null;
  added_at: string;
  updated_at: string;
}

export interface ActiveTask {
  task_id: string;
  type: string;
  stage_id: string;
  status: "QUEUED" | "RUNNING" | "CANCELLING" | string;
  phase: "QUEUED" | "PREPARING" | "DOWNLOADING" | "VERIFYING" | "COMMITTING" | string;
  cancellable: boolean;
  queue_position: number | null;
  queued_at?: string | null;
  started_at: string | null;
  completed: number;
  total: number;
  bytes_done: number;
  bytes_total: number | null;
  speed_bps?: number;
  eta_seconds?: number | null;
  current_item?: string | null;
  sequence?: number;
}

export interface SystemStateResponse {
  schema_version: number;
  data_dir: string;
  data_dir_mode: string;
  stages: StageRecord[];
  active_tasks: ActiveTask[];
}

export interface SourceInspectResult {
  trust_status: "NEW" | "TRUSTED" | "KEY_ROTATED" | string;
  existing_stage_id: string | null;
  previous_fingerprint: string | null;
  suggested_stage_id: string;
  release_url: string;
  stage_url: string | null;
  pack_id: string;
  display_name: string;
  version: string;
  channel: string;
  published: string;
  key_id: string;
  public_key: string;
  public_key_fingerprint: string;
  mc_version: string | null;
  loader: string | null;
  loader_version: string | null;
}

export interface OptionalGroupInfo {
  id: string;
  name: string;
  description: string;
  default_enabled: boolean;
  enabled: boolean;
  answered: boolean;
  file_count: number;
  total_bytes: number;
  requires: string[];
  conflicts: string[];
}

export interface SyncPlanResult {
  stage_id: string;
  current_version: string | null;
  target_version: string;
  up_to_date: boolean;
  changelog: string | null;
  summary: {
    add_count: number;
    update_count: number;
    remove_count: number;
    download_count: number;
    download_bytes: number;
  };
  optional_groups: OptionalGroupInfo[];
  unanswered_optional_group_ids: string[];
  planned_at: string;
}

export interface SyncApplyResponse {
  task_id: string;
  type: string;
  stage_id: string;
  status: string;
  phase: string;
  cancellable: boolean;
  queue_position: number | null;
  queued_at: string;
  started_at: string | null;
}

export interface SyncCancelResponse {
  task_id: string;
  accepted: boolean;
  already_cancelling: boolean;
  status?: string;
  reason?: string;
  phase: string;
}

export interface ProgressEventPayload {
  task_id: string;
  stage_id: string;
  sequence: number;
  status: string;
  phase: string;
  cancellable: boolean;
  completed: number;
  total: number;
  bytes_done: number;
  bytes_total: number | null;
  speed_bps: number;
  eta_seconds: number | null;
  current_item: string | null;
}

export interface TaskFinishedEventPayload {
  task_id: string;
  stage_id: string;
  type: string;
  status: "COMPLETED" | "CANCELLED" | "FAILED" | string;
  stage_state: string;
  finished_at: string;
  duration_ms: number;
  result: Record<string, unknown> | null;
  error: RpcError | null;
}

export interface CloseRequestedPayload {
  active_task_count: number;
}

export interface LogEntry {
  id: number;
  time: string;
  level: "info" | "event" | "error";
  summary: string;
  detail?: string;
}

const MAX_EVENT_LOGS = 150;
let nextLogId = 1;

function nowTimeLabel(): string {
  return new Date().toLocaleTimeString("en-GB", { hour12: false });
}

export function normalizeRpcError(err: unknown): RpcError {
  if (err && typeof err === "object") {
    const obj = err as Record<string, unknown>;
    if (typeof obj.code === "string" && typeof obj.message === "string") {
      return {
        code: obj.code,
        message: obj.message,
        retryable: Boolean(obj.retryable),
        details:
          obj.details && typeof obj.details === "object"
            ? (obj.details as Record<string, unknown>)
            : null,
      };
    }
  }
  return {
    code: "CLIENT_ERROR",
    message: err instanceof Error ? err.message : String(err),
    retryable: false,
    details: null,
  };
}

export async function sidecarCall<T>(
  method: string,
  params: Record<string, unknown> = {},
): Promise<T> {
  return invoke<T>("sidecar_call", { method, params });
}

interface SidecarStoreState {
  lifecycle: LifecycleSnapshot | null;
  stages: StageRecord[];
  activeTasks: ActiveTask[];
  plansByStage: Record<string, SyncPlanResult>;
  inspectResult: SourceInspectResult | null;
  stderrLogs: string[];
  stderrOpen: boolean;
  closePrompt: { activeTaskCount: number } | null;
  eventLogs: LogEntry[];
  busy: Record<string, boolean>;

  pushLog: (level: LogEntry["level"], summary: string, detail?: string) => void;
  clearLogs: () => void;
  setStderrOpen: (open: boolean) => void;
  dismissClosePrompt: () => void;
  clearInspectResult: () => void;

  initListeners: () => Promise<() => void>;
  refreshState: () => Promise<void>;
  ping: () => Promise<void>;
  restartSidecar: () => Promise<void>;
  fetchStderrLogs: () => Promise<void>;
  inspectSource: (params: {
    release_url: string;
    public_key: string;
    stage_url?: string;
  }) => Promise<void>;
  trustSource: (params: {
    release_url: string;
    public_key: string;
    expected_public_key_fingerprint: string;
    stage_url?: string | null;
    stage_id?: string;
    display_name?: string;
    allow_key_rotation: boolean;
  }) => Promise<boolean>;
  planStage: (stageId: string) => Promise<void>;
  saveOptionalSelections: (
    stageId: string,
    selections: Record<string, boolean>,
  ) => Promise<void>;
  applyStage: (stageId: string, expectedVersion?: string) => Promise<void>;
  cancelTask: (taskId: string) => Promise<void>;
  removeStage: (stageId: string, deleteInstanceFiles: boolean) => Promise<void>;
  confirmClose: () => Promise<void>;
}

export const useSidecarStore = create<SidecarStoreState>((set, get) => {
  const setBusy = (key: string, value: boolean) =>
    set((s) => ({ busy: { ...s.busy, [key]: value } }));

  const logError = (action: string, err: unknown) => {
    const norm = normalizeRpcError(err);
    get().pushLog(
      "error",
      `${action} 失败 [${norm.code}]`,
      `${norm.message}${norm.details ? ` | ${JSON.stringify(norm.details)}` : ""}`,
    );
  };

  return {
    lifecycle: null,
    stages: [],
    activeTasks: [],
    plansByStage: {},
    inspectResult: null,
    stderrLogs: [],
    stderrOpen: false,
    closePrompt: null,
    eventLogs: [],
    busy: {},

    pushLog: (level, summary, detail) =>
      set((s) => {
        const entry: LogEntry = {
          id: nextLogId++,
          time: nowTimeLabel(),
          level,
          summary,
          detail,
        };
        const next = [...s.eventLogs, entry];
        return {
          eventLogs:
            next.length > MAX_EVENT_LOGS
              ? next.slice(next.length - MAX_EVENT_LOGS)
              : next,
        };
      }),

    clearLogs: () => set({ eventLogs: [] }),
    setStderrOpen: (open) => set({ stderrOpen: open }),
    dismissClosePrompt: () => set({ closePrompt: null }),
    clearInspectResult: () => set({ inspectResult: null }),

    initListeners: async () => {
      const unlisteners: UnlistenFn[] = [];

      unlisteners.push(
        await listen<LifecycleSnapshot>("sidecar:lifecycle", (event) => {
          const prev = get().lifecycle?.state;
          const next = event.payload;
          set((s) => ({
            lifecycle: next,
            activeTasks:
              next.state === "CRASHED" ||
              next.state === "STOPPED" ||
              next.state === "RESTARTING"
                ? []
                : s.activeTasks,
          }));
          get().pushLog(
            next.state === "CRASHED" ? "error" : "event",
            `sidecar:lifecycle -> ${next.state}`,
            next.last_error ?? (next.pid ? `pid=${next.pid}` : undefined),
          );
          if (next.state === "READY" && prev !== "READY") {
            void get().refreshState();
          }
        }),
      );

      unlisteners.push(
        await listen<ProgressEventPayload>("sidecar:progress", (event) => {
          const p = event.payload;
          set((s) => {
            const existingIdx = s.activeTasks.findIndex(
              (t) => t.task_id === p.task_id,
            );
            const nextTasks = [...s.activeTasks];
            if (existingIdx >= 0) {
              const cur = nextTasks[existingIdx];
              if (
                typeof cur.sequence === "number" &&
                p.sequence <= cur.sequence
              ) {
                return s;
              }
              nextTasks[existingIdx] = {
                ...cur,
                status: p.status,
                phase: p.phase,
                cancellable: p.cancellable,
                queue_position: null,
                started_at: cur.started_at ?? new Date().toISOString(),
                completed: p.completed,
                total: p.total,
                bytes_done: p.bytes_done,
                bytes_total: p.bytes_total,
                speed_bps: p.speed_bps,
                eta_seconds: p.eta_seconds,
                current_item: p.current_item,
                sequence: p.sequence,
              };
            } else {
              nextTasks.unshift({
                task_id: p.task_id,
                type: "sync",
                stage_id: p.stage_id,
                status: p.status,
                phase: p.phase,
                cancellable: p.cancellable,
                queue_position: null,
                started_at: new Date().toISOString(),
                completed: p.completed,
                total: p.total,
                bytes_done: p.bytes_done,
                bytes_total: p.bytes_total,
                speed_bps: p.speed_bps,
                eta_seconds: p.eta_seconds,
                current_item: p.current_item,
                sequence: p.sequence,
              });
            }

            // Re-sort: running/cancelling first, queued after
            nextTasks.sort((a, b) => {
              const aQueued = a.status === "QUEUED" ? 1 : 0;
              const bQueued = b.status === "QUEUED" ? 1 : 0;
              if (aQueued !== bQueued) return aQueued - bQueued;
              if (aQueued === 1) {
                return (a.queue_position ?? 999) - (b.queue_position ?? 999);
              }
              return (a.started_at ?? "").localeCompare(b.started_at ?? "");
            });

            const nextStages = s.stages.map((st) =>
              st.stage_id === p.stage_id ? { ...st, state: "SYNCING" } : st,
            );
            return { activeTasks: nextTasks, stages: nextStages };
          });
        }),
      );

      unlisteners.push(
        await listen<TaskFinishedEventPayload>(
          "sidecar:task-finished",
          (event) => {
            const p = event.payload;
            set((s) => ({
              activeTasks: s.activeTasks.filter(
                (t) => t.task_id !== p.task_id,
              ),
              stages: s.stages.map((st) =>
                st.stage_id === p.stage_id
                  ? {
                      ...st,
                      state: p.stage_state,
                      last_error: p.error ?? null,
                    }
                  : st,
              ),
            }));
            get().pushLog(
              p.status === "FAILED" ? "error" : "event",
              `taskFinished [${p.stage_id}] ${p.status} (${p.duration_ms}ms)`,
              p.error
                ? `[${p.error.code}] ${p.error.message}`
                : p.result
                  ? JSON.stringify(p.result)
                  : undefined,
            );
            void get().refreshState();
          },
        ),
      );

      unlisteners.push(
        await listen<CloseRequestedPayload>("app:close-requested", (event) => {
          const count = event.payload?.active_task_count ?? 0;
          set({ closePrompt: { activeTaskCount: count } });
          get().pushLog(
            "event",
            `app:close-requested (active_task_count=${count})`,
          );
        }),
      );

      try {
        const snap = await invoke<LifecycleSnapshot>("sidecar_get_lifecycle");
        set({ lifecycle: snap });
        if (snap.state === "READY") {
          await get().refreshState();
        }
      } catch (err) {
        logError("sidecar_get_lifecycle", err);
      }

      return () => {
        for (const unlisten of unlisteners) {
          unlisten();
        }
      };
    },

    refreshState: async () => {
      setBusy("refreshState", true);
      try {
        const res = await sidecarCall<SystemStateResponse>("system.getState");
        set((s) => ({
          stages: res.stages,
          activeTasks: res.active_tasks.map((serverTask) => {
            const prev = s.activeTasks.find(
              (t) => t.task_id === serverTask.task_id,
            );
            return prev
              ? {
                  ...serverTask,
                  speed_bps: prev.speed_bps,
                  eta_seconds: prev.eta_seconds,
                  current_item: prev.current_item,
                  sequence: prev.sequence,
                }
              : serverTask;
          }),
          lifecycle: s.lifecycle
            ? {
                ...s.lifecycle,
                data_dir: res.data_dir,
                data_dir_mode: res.data_dir_mode,
                active_task_count: res.active_tasks.length,
              }
            : s.lifecycle,
        }));
      } catch (err) {
        logError("system.getState", err);
      } finally {
        setBusy("refreshState", false);
      }
    },

    ping: async () => {
      setBusy("ping", true);
      try {
        const res = await sidecarCall<{ pong: boolean; timestamp: string }>(
          "system.ping",
        );
        get().pushLog("info", "system.ping -> OK", JSON.stringify(res));
      } catch (err) {
        logError("system.ping", err);
      } finally {
        setBusy("ping", false);
      }
    },

    restartSidecar: async () => {
      setBusy("restart", true);
      try {
        const snap = await invoke<LifecycleSnapshot>("sidecar_restart");
        set({ lifecycle: snap, activeTasks: [] });
        get().pushLog("info", `sidecar_restart -> ${snap.state}`);
        if (snap.state === "READY") {
          await get().refreshState();
        }
      } catch (err) {
        logError("sidecar_restart", err);
      } finally {
        setBusy("restart", false);
      }
    },

    fetchStderrLogs: async () => {
      try {
        const lines = await invoke<string[]>("sidecar_get_recent_logs");
        set({ stderrLogs: lines });
      } catch (err) {
        logError("sidecar_get_recent_logs", err);
      }
    },

    inspectSource: async ({ release_url, public_key, stage_url }) => {
      setBusy("inspect", true);
      try {
        const params: Record<string, unknown> = { release_url, public_key };
        if (stage_url && stage_url.trim().length > 0) {
          params.stage_url = stage_url.trim();
        }
        const res = await sidecarCall<SourceInspectResult>(
          "source.inspect",
          params,
        );
        set({ inspectResult: res });
        get().pushLog(
          "info",
          `source.inspect -> ${res.trust_status} (${res.pack_id}@${res.version})`,
          `fp=${res.public_key_fingerprint}`,
        );
      } catch (err) {
        logError("source.inspect", err);
      } finally {
        setBusy("inspect", false);
      }
    },

    trustSource: async (params) => {
      setBusy("trust", true);
      try {
        const payload: Record<string, unknown> = {
          release_url: params.release_url,
          public_key: params.public_key,
          expected_public_key_fingerprint:
            params.expected_public_key_fingerprint,
          allow_key_rotation: params.allow_key_rotation,
        };
        if (params.stage_url !== undefined) {
          payload.stage_url = params.stage_url;
        }
        if (params.stage_id && params.stage_id.trim().length > 0) {
          payload.stage_id = params.stage_id.trim();
        }
        if (params.display_name && params.display_name.trim().length > 0) {
          payload.display_name = params.display_name.trim();
        }
        const res = await sidecarCall<{
          trust_status: string;
          stage: StageRecord;
        }>("source.trust", payload);
        get().pushLog(
          "info",
          `source.trust -> ${res.trust_status} (${res.stage.stage_id})`,
        );
        set({ inspectResult: null });
        await get().refreshState();
        return true;
      } catch (err) {
        logError("source.trust", err);
        return false;
      } finally {
        setBusy("trust", false);
      }
    },

    planStage: async (stageId) => {
      setBusy(`plan:${stageId}`, true);
      try {
        const res = await sidecarCall<SyncPlanResult>("sync.plan", {
          stage_id: stageId,
        });
        set((s) => ({
          plansByStage: { ...s.plansByStage, [stageId]: res },
        }));
        get().pushLog(
          "info",
          `sync.plan [${stageId}] ${res.current_version ?? "none"} -> ${res.target_version}`,
          `+${res.summary.add_count} ~${res.summary.update_count} -${res.summary.remove_count} (${res.summary.download_bytes} B)`,
        );
      } catch (err) {
        logError(`sync.plan(${stageId})`, err);
      } finally {
        setBusy(`plan:${stageId}`, false);
      }
    },

    saveOptionalSelections: async (stageId, selections) => {
      setBusy(`opt:${stageId}`, true);
      try {
        const res = await sidecarCall<{ enabled_groups: string[] }>(
          "sync.setOptionalSelections",
          {
            stage_id: stageId,
            selections,
            replace_all: true,
          },
        );
        get().pushLog(
          "info",
          `sync.setOptionalSelections [${stageId}]`,
          `enabled=${JSON.stringify(res.enabled_groups)}`,
        );
        await get().planStage(stageId);
      } catch (err) {
        logError(`sync.setOptionalSelections(${stageId})`, err);
      } finally {
        setBusy(`opt:${stageId}`, false);
      }
    },

    applyStage: async (stageId, expectedVersion) => {
      setBusy(`apply:${stageId}`, true);
      try {
        const params: Record<string, unknown> = {
          stage_id: stageId,
          allow_optional_prompt: false,
        };
        if (expectedVersion) {
          params.expected_version = expectedVersion;
        }
        const res = await sidecarCall<SyncApplyResponse>("sync.apply", params);
        get().pushLog(
          "info",
          `sync.apply [${stageId}] -> ${res.status}${res.queue_position ? ` (#${res.queue_position})` : ""}`,
          `task_id=${res.task_id}`,
        );
        await get().refreshState();
      } catch (err) {
        logError(`sync.apply(${stageId})`, err);
      } finally {
        setBusy(`apply:${stageId}`, false);
      }
    },

    cancelTask: async (taskId) => {
      setBusy(`cancel:${taskId}`, true);
      try {
        const res = await sidecarCall<SyncCancelResponse>("sync.cancel", {
          task_id: taskId,
        });
        get().pushLog(
          res.accepted ? "info" : "error",
          `sync.cancel [${taskId}] accepted=${res.accepted} phase=${res.phase}`,
          res.reason ?? res.status,
        );
        await get().refreshState();
      } catch (err) {
        logError(`sync.cancel(${taskId})`, err);
      } finally {
        setBusy(`cancel:${taskId}`, false);
      }
    },

    removeStage: async (stageId, deleteInstanceFiles) => {
      setBusy(`remove:${stageId}`, true);
      try {
        const res = await sidecarCall<{
          removed: boolean;
          deleted_instance_files: boolean;
          deleted_stage_cache: boolean;
        }>("source.remove", {
          stage_id: stageId,
          delete_instance_files: deleteInstanceFiles,
          delete_stage_cache: true,
        });
        set((s) => {
          const nextPlans = { ...s.plansByStage };
          delete nextPlans[stageId];
          return { plansByStage: nextPlans };
        });
        get().pushLog(
          "info",
          `source.remove [${stageId}]`,
          `deleted_instance_files=${res.deleted_instance_files}, deleted_stage_cache=${res.deleted_stage_cache}`,
        );
        await get().refreshState();
      } catch (err) {
        logError(`source.remove(${stageId})`, err);
      } finally {
        setBusy(`remove:${stageId}`, false);
      }
    },

    confirmClose: async () => {
      setBusy("close", true);
      try {
        await invoke("app_confirm_close");
      } catch (err) {
        logError("app_confirm_close", err);
        setBusy("close", false);
      }
    },
  };
});
