import { listen, type UnlistenFn } from "@tauri-apps/api/event";
import { create } from "zustand";
import { useShallow } from "zustand/react/shallow";
import {
  confirmAppClose,
  getPlatformInfo,
  getSidecarLifecycle,
  getSidecarRecentLogs,
  normalizeRpcError,
  restartSidecarProcess,
  rpcApplySync,
  rpcCancelSync,
  rpcGetState,
  rpcInspectSource,
  rpcPing,
  rpcPlanSync,
  rpcRefreshStage,
  rpcRemoveStage,
  rpcSetOptionalSelections,
  rpcSystemInfo,
  rpcTrustSource,
  sidecarCall,
} from "../lib/tauriApi";
import type {
  ActiveTask,
  CloseRequestedPayload,
  LifecycleSnapshot,
  LifecycleState,
  LogEntry,
  OptionalGroupInfo,
  PlatformInfo,
  ProgressEventPayload,
  RpcError,
  SourceInspectResult,
  StagePresentation,
  StageRecord,
  StageRefreshPolicy,
  StageRefreshResult,
  StageSummary,
  SyncApplyResponse,
  SyncCancelResponse,
  SyncPlanResult,
  SystemInfoResponse,
  SystemStateResponse,
  TaskFinishedEventPayload,
  TaskSummary,
} from "../types/ipc";

export type {
  ActiveTask,
  CloseRequestedPayload,
  LifecycleSnapshot,
  LifecycleState,
  LogEntry,
  OptionalGroupInfo,
  PlatformInfo,
  ProgressEventPayload,
  RpcError,
  SourceInspectResult,
  StagePresentation,
  StageRecord,
  StageRefreshPolicy,
  StageRefreshResult,
  StageSummary,
  SyncApplyResponse,
  SyncCancelResponse,
  SyncPlanResult,
  SystemInfoResponse,
  SystemStateResponse,
  TaskFinishedEventPayload,
  TaskSummary,
};
export { normalizeRpcError, sidecarCall };

const MAX_EVENT_LOGS = 150;
let nextLogId = 1;
const stageRefreshSeq: Record<string, number> = {};

function nowTimeLabel(): string {
  return new Date().toLocaleTimeString("en-GB", { hour12: false });
}

function sortTasks(tasks: TaskSummary[]): TaskSummary[] {
  return [...tasks].sort((a, b) => {
    const aQueued = a.status === "QUEUED" ? 1 : 0;
    const bQueued = b.status === "QUEUED" ? 1 : 0;
    if (aQueued !== bQueued) return aQueued - bQueued;
    if (aQueued === 1) {
      return (a.queue_position ?? 999) - (b.queue_position ?? 999);
    }
    return (a.started_at ?? "").localeCompare(b.started_at ?? "");
  });
}

interface SidecarStoreState {
  platform: PlatformInfo | null;
  systemInfo: SystemInfoResponse | null;
  lifecycle: LifecycleSnapshot | null;
  stages: StageSummary[];
  selectedStageId: string | null;
  activeTasks: TaskSummary[];
  stagePresentations: Record<string, StageRefreshResult>;
  stageErrors: Record<string, RpcError | null>;
  stageRefreshing: Record<string, boolean>;
  dismissedBannerKeys: Record<string, string>;
  plansByStage: Record<string, SyncPlanResult>;
  inspectResult: SourceInspectResult | null;
  inspectError: RpcError | null;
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
  dismissStageBanner: (stageId: string, bannerKey: string) => void;
  selectStage: (stageId: string | null) => void;

  initListeners: () => Promise<() => void>;
  refreshState: (options?: { hydrateStages?: boolean }) => Promise<void>;
  fetchSystemInfo: () => Promise<void>;
  hydrateStageTwoPhase: (stageId: string) => Promise<void>;
  refreshStage: (
    stageId: string,
    policy: StageRefreshPolicy,
    options?: { silentError?: boolean },
  ) => Promise<StageRefreshResult | null>;
  ping: () => Promise<void>;
  restartSidecar: () => Promise<void>;
  fetchStderrLogs: () => Promise<void>;
  inspectSource: (params: {
    release_url: string;
    public_key: string;
    stage_url?: string;
  }) => Promise<boolean>;
  trustSource: (params: {
    release_url: string;
    public_key: string;
    expected_public_key_fingerprint: string;
    stage_url?: string | null;
    stage_id?: string;
    display_name?: string;
    allow_key_rotation: boolean;
  }) => Promise<boolean>;
  planStage: (stageId: string) => Promise<SyncPlanResult | null>;
  saveOptionalSelections: (
    stageId: string,
    selections: Record<string, boolean>,
  ) => Promise<boolean>;
  applyStage: (stageId: string, expectedVersion?: string) => Promise<boolean>;
  cancelTask: (taskId: string) => Promise<void>;
  removeStage: (
    stageId: string,
    deleteInstanceFiles: boolean,
  ) => Promise<boolean>;
  confirmClose: () => Promise<void>;
}

export const useSidecarStore = create<SidecarStoreState>((set, get) => {
  const setBusy = (key: string, value: boolean) =>
    set((s) => ({ busy: { ...s.busy, [key]: value } }));

  const logError = (action: string, err: unknown): RpcError => {
    const norm = normalizeRpcError(err);
    get().pushLog(
      "error",
      `${action} 失败 [${norm.code}]`,
      `${norm.message}${norm.details ? ` | ${JSON.stringify(norm.details)}` : ""}`,
    );
    return norm;
  };

  return {
    platform: null,
    systemInfo: null,
    lifecycle: null,
    stages: [],
    selectedStageId: null,
    activeTasks: [],
    stagePresentations: {},
    stageErrors: {},
    stageRefreshing: {},
    dismissedBannerKeys: {},
    plansByStage: {},
    inspectResult: null,
    inspectError: null,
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
    clearInspectResult: () => set({ inspectResult: null, inspectError: null }),

    dismissStageBanner: (stageId, bannerKey) =>
      set((s) => ({
        dismissedBannerKeys: { ...s.dismissedBannerKeys, [stageId]: bannerKey },
      })),

    selectStage: (stageId) => {
      const prev = get().selectedStageId;
      set({ selectedStageId: stageId });
      if (stageId && stageId !== prev && get().lifecycle?.state === "READY") {
        void get().hydrateStageTwoPhase(stageId);
      }
    },

    initListeners: async () => {
      const unlisteners: UnlistenFn[] = [];

      // Fetch OS platform early so titlebar chrome renders correctly on first frame
      void getPlatformInfo()
        .then((platform) => set({ platform }))
        .catch(() => {
          set({ platform: { os: "other" } });
        });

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
            void get().fetchSystemInfo();
            void get().refreshState({ hydrateStages: true });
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

            const sorted = sortTasks(nextTasks);
            const nextStages = s.stages.map((st) =>
              st.stage_id === p.stage_id ? { ...st, state: "SYNCING" } : st,
            );
            return { activeTasks: sorted, stages: nextStages };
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

            void (async () => {
              await get().refreshState();
              if (p.status === "COMPLETED") {
                const selected = get().selectedStageId;
                if (selected) {
                  await get().refreshStage(selected, "cache_only");
                }
                if (p.stage_id !== selected) {
                  await get().refreshStage(p.stage_id, "cache_only", {
                    silentError: true,
                  });
                }
              }
            })();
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
        const snap = await getSidecarLifecycle();
        set({ lifecycle: snap });
        if (snap.state === "READY") {
          void get().fetchSystemInfo();
          await get().refreshState({ hydrateStages: true });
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

    fetchSystemInfo: async () => {
      try {
        const info = await rpcSystemInfo();
        set({ systemInfo: info });
      } catch (err) {
        logError("system.info", err);
      }
    },

    refreshState: async (options) => {
      setBusy("refreshState", true);
      try {
        const res = await rpcGetState();
        const prevSelected = get().selectedStageId;
        const nextSelected =
          prevSelected && res.stages.some((st) => st.stage_id === prevSelected)
            ? prevSelected
            : (res.stages[0]?.stage_id ?? null);

        set((s) => {
          // Prune presentation/error cache entries for stages no longer present
          const validIds = new Set(res.stages.map((st) => st.stage_id));
          const nextPresentations: Record<string, StageRefreshResult> = {};
          for (const [id, val] of Object.entries(s.stagePresentations)) {
            if (validIds.has(id)) nextPresentations[id] = val;
          }
          const nextErrors: Record<string, RpcError | null> = {};
          for (const [id, val] of Object.entries(s.stageErrors)) {
            if (validIds.has(id)) nextErrors[id] = val;
          }

          return {
            stages: res.stages,
            selectedStageId: nextSelected,
            stagePresentations: nextPresentations,
            stageErrors: nextErrors,
            activeTasks: sortTasks(
              res.active_tasks.map((serverTask) => {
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
            ),
            lifecycle: s.lifecycle
              ? {
                  ...s.lifecycle,
                  data_dir: res.data_dir,
                  data_dir_mode: res.data_dir_mode,
                  active_task_count: res.active_tasks.length,
                }
              : s.lifecycle,
          };
        });

        if (options?.hydrateStages && nextSelected) {
          void get().hydrateStageTwoPhase(nextSelected);
          // Populate cached sidebar logos for other stages without network requests
          for (const st of res.stages) {
            if (
              st.stage_id !== nextSelected &&
              !get().stagePresentations[st.stage_id]
            ) {
              void get().refreshStage(st.stage_id, "cache_only", {
                silentError: true,
              });
            }
          }
        }
      } catch (err) {
        logError("system.getState", err);
      } finally {
        setBusy("refreshState", false);
      }
    },

    hydrateStageTwoPhase: async (stageId) => {
      await get().refreshStage(stageId, "cache_only");
      // Guard against stage removal before starting phase 2
      if (!get().stages.some((st) => st.stage_id === stageId)) {
        return;
      }
      void get().refreshStage(stageId, "conditional");
    },

    refreshStage: async (stageId, policy, options) => {
      const seq = (stageRefreshSeq[stageId] ?? 0) + 1;
      stageRefreshSeq[stageId] = seq;

      if (policy !== "cache_only") {
        set((s) => ({
          stageRefreshing: { ...s.stageRefreshing, [stageId]: true },
        }));
      }

      try {
        const result = await rpcRefreshStage({ stage_id: stageId, policy });
        // Ignore stale out-of-order response or removed stage
        if (
          stageRefreshSeq[stageId] !== seq ||
          !get().stages.some((st) => st.stage_id === stageId)
        ) {
          return result;
        }

        set((s) => ({
          stagePresentations: {
            ...s.stagePresentations,
            [stageId]: result,
          },
          stageErrors: {
            ...s.stageErrors,
            [stageId]: null,
          },
          stages: s.stages.map((st) =>
            st.stage_id === stageId
              ? {
                  ...st,
                  stage_revision: result.revision,
                  stage_theme_color: result.presentation.theme_color,
                }
              : st,
          ),
        }));

        if (policy !== "cache_only") {
          get().pushLog(
            result.status === "STALE_OFFLINE" ? "error" : "info",
            `source.refreshStage [${stageId}] (${policy}) -> ${result.status}`,
            result.refresh_error
              ? `[${result.refresh_error.code}] ${result.refresh_error.message}`
              : result.revision != null
                ? `rev=${result.revision}, announcements=${result.announcements_source}`
                : `announcements=${result.announcements_source}`,
          );
        }
        return result;
      } catch (err) {
        const norm = options?.silentError
          ? normalizeRpcError(err)
          : logError(`source.refreshStage(${stageId}, ${policy})`, err);

        // Preserve any previously valid stagePresentations[stageId] on error!
        if (
          stageRefreshSeq[stageId] === seq &&
          get().stages.some((st) => st.stage_id === stageId)
        ) {
          set((s) => {
            const nextDismissed = { ...s.dismissedBannerKeys };
            delete nextDismissed[stageId];
            return {
              stageErrors: {
                ...s.stageErrors,
                [stageId]: norm,
              },
              dismissedBannerKeys: nextDismissed,
            };
          });
        }
        return null;
      } finally {
        if (policy !== "cache_only" && stageRefreshSeq[stageId] === seq) {
          set((s) => ({
            stageRefreshing: { ...s.stageRefreshing, [stageId]: false },
          }));
        }
      }
    },

    ping: async () => {
      setBusy("ping", true);
      try {
        const res = await rpcPing();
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
        const snap = await restartSidecarProcess();
        set({ lifecycle: snap, activeTasks: [] });
        get().pushLog("info", `sidecar_restart -> ${snap.state}`);
        if (snap.state === "READY") {
          void get().fetchSystemInfo();
          await get().refreshState({ hydrateStages: true });
        }
      } catch (err) {
        logError("sidecar_restart", err);
      } finally {
        setBusy("restart", false);
      }
    },

    fetchStderrLogs: async () => {
      try {
        const lines = await getSidecarRecentLogs();
        set({ stderrLogs: lines });
      } catch (err) {
        logError("sidecar_get_recent_logs", err);
      }
    },

    inspectSource: async ({ release_url, public_key, stage_url }) => {
      setBusy("inspect", true);
      set({ inspectError: null });
      try {
        const res = await rpcInspectSource({
          release_url,
          public_key,
          stage_url,
        });
        set({ inspectResult: res, inspectError: null });
        get().pushLog(
          "info",
          `source.inspect -> ${res.trust_status} (${res.pack_id}@${res.version})`,
          `fp=${res.public_key_fingerprint}`,
        );
        return true;
      } catch (err) {
        const norm = logError("source.inspect", err);
        set({ inspectError: norm });
        return false;
      } finally {
        setBusy("inspect", false);
      }
    },

    trustSource: async (params) => {
      setBusy("trust", true);
      set({ inspectError: null });
      try {
        const res = await rpcTrustSource(params);
        const trustedStageId = res.stage.stage_id;
        get().pushLog(
          "info",
          `source.trust -> ${res.trust_status} (${trustedStageId})`,
        );
        set({
          inspectResult: null,
          inspectError: null,
          selectedStageId: trustedStageId,
        });
        await get().refreshState();
        // Hydrate the newly trusted / updated stage immediately (cache_only -> conditional)
        await get().hydrateStageTwoPhase(trustedStageId);
        return true;
      } catch (err) {
        const norm = logError("source.trust", err);
        set({ inspectError: norm });
        return false;
      } finally {
        setBusy("trust", false);
      }
    },

    planStage: async (stageId) => {
      setBusy(`plan:${stageId}`, true);
      try {
        const res = await rpcPlanSync(stageId);
        set((s) => ({
          plansByStage: { ...s.plansByStage, [stageId]: res },
        }));
        get().pushLog(
          "info",
          `sync.plan [${stageId}] ${res.current_version ?? "none"} -> ${res.target_version}`,
          `+${res.summary.add_count} ~${res.summary.update_count} -${res.summary.remove_count} (${res.summary.download_bytes} B)`,
        );
        return res;
      } catch (err) {
        logError(`sync.plan(${stageId})`, err);
        return null;
      } finally {
        setBusy(`plan:${stageId}`, false);
      }
    },

    saveOptionalSelections: async (stageId, selections) => {
      setBusy(`opt:${stageId}`, true);
      try {
        const res = await rpcSetOptionalSelections(stageId, selections, true);
        get().pushLog(
          "info",
          `sync.setOptionalSelections [${stageId}]`,
          `enabled=${JSON.stringify(res.enabled_groups)}`,
        );
        await get().planStage(stageId);
        return true;
      } catch (err) {
        logError(`sync.setOptionalSelections(${stageId})`, err);
        return false;
      } finally {
        setBusy(`opt:${stageId}`, false);
      }
    },

    applyStage: async (stageId, expectedVersion) => {
      setBusy(`apply:${stageId}`, true);
      try {
        const res = await rpcApplySync(stageId, expectedVersion);
        get().pushLog(
          "info",
          `sync.apply [${stageId}] -> ${res.status}${res.queue_position ? ` (#${res.queue_position})` : ""}`,
          `task_id=${res.task_id}`,
        );
        await get().refreshState();
        return true;
      } catch (err) {
        logError(`sync.apply(${stageId})`, err);
        return false;
      } finally {
        setBusy(`apply:${stageId}`, false);
      }
    },

    cancelTask: async (taskId) => {
      setBusy(`cancel:${taskId}`, true);
      try {
        const res = await rpcCancelSync(taskId);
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
        const res = await rpcRemoveStage({
          stage_id: stageId,
          delete_instance_files: deleteInstanceFiles,
          delete_stage_cache: true,
        });
        delete stageRefreshSeq[stageId];
        set((s) => {
          const nextPlans = { ...s.plansByStage };
          const nextPresentations = { ...s.stagePresentations };
          const nextErrors = { ...s.stageErrors };
          const nextRefreshing = { ...s.stageRefreshing };
          const nextDismissed = { ...s.dismissedBannerKeys };
          delete nextPlans[stageId];
          delete nextPresentations[stageId];
          delete nextErrors[stageId];
          delete nextRefreshing[stageId];
          delete nextDismissed[stageId];

          const remaining = s.stages.filter((st) => st.stage_id !== stageId);
          const nextSelected =
            s.selectedStageId === stageId
              ? (remaining[0]?.stage_id ?? null)
              : s.selectedStageId;

          return {
            selectedStageId: nextSelected,
            plansByStage: nextPlans,
            stagePresentations: nextPresentations,
            stageErrors: nextErrors,
            stageRefreshing: nextRefreshing,
            dismissedBannerKeys: nextDismissed,
          };
        });
        get().pushLog(
          "info",
          `source.remove [${stageId}]`,
          `deleted_instance_files=${res.deleted_instance_files}, deleted_stage_cache=${res.deleted_stage_cache}`,
        );
        await get().refreshState();
        const nextSelected = get().selectedStageId;
        if (nextSelected && !get().stagePresentations[nextSelected]) {
          void get().hydrateStageTwoPhase(nextSelected);
        }
        return true;
      } catch (err) {
        logError(`source.remove(${stageId})`, err);
        return false;
      } finally {
        setBusy(`remove:${stageId}`, false);
      }
    },

    confirmClose: async () => {
      setBusy("close", true);
      try {
        await confirmAppClose();
      } catch (err) {
        logError("app_confirm_close", err);
        setBusy("close", false);
      }
    },
  };
});

/** Fine-grained selector: returns stable list of active task IDs only. */
export function useActiveTaskIds(): string[] {
  return useSidecarStore(
    useShallow((s) => s.activeTasks.map((t) => t.task_id)),
  );
}

/** Fine-grained selector: subscribes to a single task by `task_id`. */
export function useTaskById(taskId: string): TaskSummary | undefined {
  return useSidecarStore((s) =>
    s.activeTasks.find((t) => t.task_id === taskId),
  );
}

/** Fine-grained selector: subscribes to the active task for a single `stage_id`. */
export function useStageActiveTask(
  stageId: string | null | undefined,
): TaskSummary | undefined {
  return useSidecarStore((s) =>
    stageId ? s.activeTasks.find((t) => t.stage_id === stageId) : undefined,
  );
}

/** Fine-grained selector: subscribes to a single stage summary by `stage_id`. */
export function useStageById(
  stageId: string | null | undefined,
): StageSummary | undefined {
  return useSidecarStore((s) =>
    stageId ? s.stages.find((st) => st.stage_id === stageId) : undefined,
  );
}

/** Fine-grained selector: subscribes to a single stage's cached presentation. */
export function useStagePresentation(
  stageId: string | null | undefined,
): StageRefreshResult | undefined {
  return useSidecarStore((s) =>
    stageId ? s.stagePresentations[stageId] : undefined,
  );
}

/** Fine-grained selector: subscribes to a single stage's latest refresh error. */
export function useStageError(
  stageId: string | null | undefined,
): RpcError | null {
  return useSidecarStore((s) => (stageId ? (s.stageErrors[stageId] ?? null) : null));
}
