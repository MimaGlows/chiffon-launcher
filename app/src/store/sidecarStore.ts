import { listen, type UnlistenFn } from "@tauri-apps/api/event";
import { create } from "zustand";
import { useShallow } from "zustand/react/shallow";
import {
  authCancelLogin,
  authGetStatus,
  authLoginDeviceCode,
  authLoginPkce,
  authLogout,
  confirmAppClose,
  gameLaunch,
  gameListRunning,
  gameTerminate,
  getPlatformInfo,
  getSidecarLifecycle,
  getSidecarRecentLogs,
  normalizeRpcError,
  restartSidecarProcess,
  rpcApplySync,
  rpcCancelTask,
  rpcEnsureInstall,
  rpcEnsureJava,
  rpcGetState,
  rpcInspectSource,
  rpcPing,
  rpcPlanSync,
  rpcQueryServer,
  rpcRefreshStage,
  rpcRemoveStage,
  rpcSetOptionalSelections,
  rpcSystemInfo,
  rpcTrustSource,
  sidecarCall,
} from "../lib/tauriApi";
import type {
  ActiveTask,
  AuthStatus,
  CloseRequestedPayload,
  DeviceCodePrompt,
  GameStateChangedEvent,
  LifecycleSnapshot,
  LifecycleState,
  LogEntry,
  OptionalGroupInfo,
  PlatformInfo,
  ProgressEventPayload,
  RpcError,
  RunningGameSummary,
  ServerStatusResult,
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
  AuthStatus,
  CloseRequestedPayload,
  DeviceCodePrompt,
  GameStateChangedEvent,
  LifecycleSnapshot,
  LifecycleState,
  LogEntry,
  OptionalGroupInfo,
  PlatformInfo,
  ProgressEventPayload,
  RpcError,
  RunningGameSummary,
  ServerStatusResult,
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
const LOCAL_STATUS_FORCE_COOLDOWN_MS = 5000;
let nextLogId = 1;

// Monotonic per-stage generation tokens to discard stale out-of-order responses
// and late responses after `source.remove` (even if the same stage_id is later re-added).
const stageRefreshSeq: Record<string, number> = {};
const serverStatusSeq: Record<string, number> = {};

// Resolvers for awaiting background `runtime.ensureJava` / `install.ensure` task completion during launch.
const taskFinishWaiters = new Map<
  string,
  Array<(payload: TaskFinishedEventPayload) => void>
>();
const recentFinishedTasks = new Map<string, TaskFinishedEventPayload>();

function notifyTaskFinishedWaiters(payload: TaskFinishedEventPayload): void {
  if (recentFinishedTasks.size >= 64) {
    const oldestKey = recentFinishedTasks.keys().next().value;
    if (oldestKey) recentFinishedTasks.delete(oldestKey);
  }
  recentFinishedTasks.set(payload.task_id, payload);
  const waiters = taskFinishWaiters.get(payload.task_id);
  if (waiters) {
    taskFinishWaiters.delete(payload.task_id);
    for (const resolve of waiters) {
      resolve(payload);
    }
  }
}

function waitForTaskCompletion(
  taskId: string,
): Promise<TaskFinishedEventPayload> {
  const already = recentFinishedTasks.get(taskId);
  if (already) {
    return Promise.resolve(already);
  }
  return new Promise<TaskFinishedEventPayload>((resolve) => {
    const list = taskFinishWaiters.get(taskId) ?? [];
    list.push(resolve);
    taskFinishWaiters.set(taskId, list);
  });
}

function nextRefreshGen(stageId: string): number {
  const next = (stageRefreshSeq[stageId] ?? 0) + 1;
  stageRefreshSeq[stageId] = next;
  return next;
}

function nextStatusGen(stageId: string): number {
  const next = (serverStatusSeq[stageId] ?? 0) + 1;
  serverStatusSeq[stageId] = next;
  return next;
}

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

function pruneRecord<T>(
  record: Record<string, T>,
  validIds: Set<string>,
): Record<string, T> {
  const next: Record<string, T> = {};
  for (const [id, val] of Object.entries(record)) {
    if (validIds.has(id)) {
      next[id] = val;
    }
  }
  return next;
}

interface SidecarStoreState {
  platform: PlatformInfo | null;
  systemInfo: SystemInfoResponse | null;
  lifecycle: LifecycleSnapshot | null;
  hasHydratedState: boolean;
  stages: StageSummary[];
  selectedStageId: string | null;
  activeTasks: TaskSummary[];
  runningGames: Record<string, RunningGameSummary>;
  launchingStages: Record<string, boolean>;
  launchErrorsByStage: Record<string, RpcError | null>;
  authStatus: AuthStatus | null;
  stagePresentations: Record<string, StageRefreshResult>;
  stageErrors: Record<string, RpcError | null>;
  stageRefreshing: Record<string, boolean>;
  serverStatusByStage: Record<string, ServerStatusResult>;
  serverStatusChecking: Record<string, boolean>;
  serverStatusErrors: Record<string, RpcError | null>;
  serverStatusCooldownUntil: Record<string, number>;
  dismissedBannerKeys: Record<string, string>;
  plansByStage: Record<string, SyncPlanResult>;
  planErrorsByStage: Record<string, RpcError | null>;
  inspectResult: SourceInspectResult | null;
  inspectError: RpcError | null;
  stderrLogs: string[];
  stderrOpen: boolean;
  closePrompt: { activeTaskCount: number } | null;
  eventLogs: LogEntry[];
  pendingActions: Record<string, boolean>;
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
  queryServerStatus: (
    stageId: string,
    options?: { force?: boolean; timeoutMs?: number },
  ) => Promise<ServerStatusResult | null>;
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
  fetchAuthStatus: () => Promise<AuthStatus | null>;
  loginPkce: () => Promise<boolean>;
  loginDeviceCode: () => Promise<DeviceCodePrompt | null>;
  cancelLogin: () => Promise<void>;
  logoutAuth: () => Promise<boolean>;
  launchStage: (
    stageId: string,
    options?: {
      onRequireLogin?: () => void;
      onOpenTasks?: () => void;
    },
  ) => Promise<boolean>;
  terminateGame: (stageId: string) => Promise<boolean>;
  confirmClose: () => Promise<void>;
}

export const useSidecarStore = create<SidecarStoreState>((set, get) => {
  const setPending = (key: string, value: boolean) =>
    set((s) => {
      const next = { ...s.pendingActions, [key]: value };
      return { pendingActions: next, busy: next };
    });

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
    hasHydratedState: false,
    stages: [],
    selectedStageId: null,
    activeTasks: [],
    runningGames: {},
    launchingStages: {},
    launchErrorsByStage: {},
    authStatus: null,
    stagePresentations: {},
    stageErrors: {},
    stageRefreshing: {},
    serverStatusByStage: {},
    serverStatusChecking: {},
    serverStatusErrors: {},
    serverStatusCooldownUntil: {},
    dismissedBannerKeys: {},
    plansByStage: {},
    planErrorsByStage: {},
    inspectResult: null,
    inspectError: null,
    stderrLogs: [],
    stderrOpen: false,
    closePrompt: null,
    eventLogs: [],
    pendingActions: {},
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
            const nextStages = p.stage_id
              ? s.stages.map((st) =>
                  st.stage_id === p.stage_id && st.state !== "RUNNING"
                    ? { ...st, state: "SYNCING" }
                    : st,
                )
              : s.stages;
            return { activeTasks: sorted, stages: nextStages };
          });
        }),
      );

      unlisteners.push(
        await listen<TaskFinishedEventPayload>(
          "sidecar:task-finished",
          (event) => {
            const p = event.payload;
            notifyTaskFinishedWaiters(p);
            set((s) => ({
              activeTasks: s.activeTasks.filter(
                (t) => t.task_id !== p.task_id,
              ),
              stages: p.stage_id
                ? s.stages.map((st) =>
                    st.stage_id === p.stage_id
                      ? {
                          ...st,
                          state: p.stage_state,
                          last_error: p.error ?? null,
                        }
                      : st,
                  )
                : s.stages,
            }));
            get().pushLog(
              p.status === "FAILED" ? "error" : "event",
              `taskFinished [${p.stage_id ?? p.type}] ${p.status} (${p.duration_ms}ms)`,
              p.error
                ? `[${p.error.code}] ${p.error.message}`
                : p.result
                  ? JSON.stringify(p.result)
                  : undefined,
            );

            void (async () => {
              await get().refreshState();
              if (p.status === "COMPLETED" && p.stage_id) {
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
        await listen<AuthStatus>("auth:state-changed", (event) => {
          const next = event.payload;
          set({ authStatus: next });
          get().pushLog(
            next.last_error ? "error" : "event",
            `auth:state-changed -> ${next.logged_in ? (next.active_account?.username ?? "logged_in") : next.login_in_progress ? `login(${next.login_mode ?? "active"})` : "signed_out"}`,
            next.last_error
              ? `[${next.last_error.code}] ${next.last_error.message}`
              : undefined,
          );
        }),
      );

      unlisteners.push(
        await listen<GameStateChangedEvent>(
          "sidecar:game-state-changed",
          (event) => {
            const p = event.payload;
            set((s) => {
              const nextRunning = { ...s.runningGames };
              if (p.state === "RUNNING" || p.state === "LAUNCHING") {
                nextRunning[p.stage_id] = {
                  stage_id: p.stage_id,
                  version_id: p.version_id ?? "",
                  pid: p.pid ?? 0,
                  state: p.state,
                  started_at:
                    nextRunning[p.stage_id]?.started_at ?? p.timestamp,
                  log_file: p.log_file ?? "",
                };
              } else {
                delete nextRunning[p.stage_id];
              }

              const nextStages = s.stages.map((st) => {
                if (st.stage_id !== p.stage_id) return st;
                if (p.state === "LAUNCHING" || p.state === "RUNNING") {
                  return { ...st, state: p.state };
                }
                return { ...st, state: "IDLE" };
              });

              return {
                runningGames: nextRunning,
                stages: nextStages,
              };
            });

            get().pushLog(
              p.crashed ? "error" : "event",
              `gameStateChanged [${p.stage_id}] -> ${p.state}${p.pid ? ` (pid=${p.pid})` : ""}`,
              p.exit_code != null
                ? `exit_code=${p.exit_code}, crashed=${p.crashed}`
                : undefined,
            );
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

      void get().fetchAuthStatus();
      void gameListRunning()
        .then((list) => {
          const map: Record<string, RunningGameSummary> = {};
          for (const g of list) {
            map[g.stage_id] = g;
          }
          set({ runningGames: map });
        })
        .catch(() => {
          // Ignore outside Tauri runtime
        });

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
      setPending("refreshState", true);
      try {
        const res = await rpcGetState();
        const prevSelected = get().selectedStageId;
        const nextSelected =
          prevSelected && res.stages.some((st) => st.stage_id === prevSelected)
            ? prevSelected
            : (res.stages[0]?.stage_id ?? null);

        set((s) => {
          const validIds = new Set(res.stages.map((st) => st.stage_id));
          const nextRunning: Record<string, RunningGameSummary> = {};
          if (Array.isArray(res.running_games)) {
            for (const g of res.running_games) {
              if (validIds.has(g.stage_id)) {
                nextRunning[g.stage_id] = g;
              }
            }
          } else {
            for (const [id, g] of Object.entries(s.runningGames)) {
              if (validIds.has(id)) {
                nextRunning[id] = g;
              }
            }
          }
          return {
            hasHydratedState: true,
            stages: res.stages,
            selectedStageId: nextSelected,
            runningGames: nextRunning,
            launchErrorsByStage: pruneRecord(s.launchErrorsByStage, validIds),
            stagePresentations: pruneRecord(s.stagePresentations, validIds),
            stageErrors: pruneRecord(s.stageErrors, validIds),
            stageRefreshing: pruneRecord(s.stageRefreshing, validIds),
            serverStatusByStage: pruneRecord(s.serverStatusByStage, validIds),
            serverStatusChecking: pruneRecord(s.serverStatusChecking, validIds),
            serverStatusErrors: pruneRecord(s.serverStatusErrors, validIds),
            serverStatusCooldownUntil: pruneRecord(
              s.serverStatusCooldownUntil,
              validIds,
            ),
            plansByStage: pruneRecord(s.plansByStage, validIds),
            planErrorsByStage: pruneRecord(s.planErrorsByStage, validIds),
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
          // Populate cached sidebar logos for other stages without network requests (never queries server status)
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
        setPending("refreshState", false);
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
      const seq = nextRefreshGen(stageId);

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

        const prevStatus = get().serverStatusByStage[stageId];
        const prevChecking = Boolean(get().serverStatusChecking[stageId]);

        set((s) => {
          const nextServerStatus = { ...s.serverStatusByStage };
          const nextServerErrors = { ...s.serverStatusErrors };
          if (!result.server_address) {
            delete nextServerStatus[stageId];
            delete nextServerErrors[stageId];
          }
          return {
            stagePresentations: {
              ...s.stagePresentations,
              [stageId]: result,
            },
            stageErrors: {
              ...s.stageErrors,
              [stageId]: null,
            },
            serverStatusByStage: nextServerStatus,
            serverStatusErrors: nextServerErrors,
            stages: s.stages.map((st) =>
              st.stage_id === stageId
                ? {
                    ...st,
                    stage_revision: result.revision,
                    stage_theme_color: result.presentation.theme_color,
                  }
                : st,
            ),
          };
        });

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

        // Only query live server status for the currently selected stage when server_address is non-empty.
        // Never auto-poll unselected stages in the sidebar.
        if (
          result.server_address &&
          get().selectedStageId === stageId &&
          get().lifecycle?.state === "READY"
        ) {
          const addressChanged =
            Boolean(prevStatus) &&
            prevStatus.address !== result.server_address;
          const needsInitialQuery = !prevStatus && !prevChecking;
          const shouldRefreshOnSelect = policy === "cache_only" && !prevChecking;
          if (
            addressChanged ||
            needsInitialQuery ||
            shouldRefreshOnSelect ||
            policy === "force"
          ) {
            void get().queryServerStatus(stageId, { force: false });
          }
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

    queryServerStatus: async (stageId, options) => {
      const force = Boolean(options?.force);
      if (get().lifecycle?.state !== "READY") {
        return null;
      }
      if (!get().stages.some((st) => st.stage_id === stageId)) {
        return null;
      }
      if (force) {
        const until = get().serverStatusCooldownUntil[stageId] ?? 0;
        if (until > Date.now()) {
          return null;
        }
      }

      const seq = nextStatusGen(stageId);
      set((s) => ({
        serverStatusChecking: { ...s.serverStatusChecking, [stageId]: true },
        serverStatusErrors: { ...s.serverStatusErrors, [stageId]: null },
        ...(force
          ? {
              serverStatusCooldownUntil: {
                ...s.serverStatusCooldownUntil,
                [stageId]: Date.now() + LOCAL_STATUS_FORCE_COOLDOWN_MS,
              },
            }
          : {}),
      }));

      try {
        const result = await rpcQueryServer({
          stage_id: stageId,
          force,
          timeout_ms: options?.timeoutMs,
        });

        // Discard stale generation or response for a stage that was removed
        if (
          serverStatusSeq[stageId] !== seq ||
          !get().stages.some((st) => st.stage_id === stageId)
        ) {
          return result;
        }

        set((s) => ({
          serverStatusByStage: { ...s.serverStatusByStage, [stageId]: result },
          serverStatusErrors: { ...s.serverStatusErrors, [stageId]: null },
        }));

        if (force || result.status === "OFFLINE") {
          get().pushLog(
            result.status === "OFFLINE" ? "error" : "info",
            `status.queryServer [${stageId}] -> ${result.status}`,
            result.status === "ONLINE"
              ? `${result.online_players ?? "?"}/${result.max_players ?? "?"} latency=${result.latency_ms ?? "n/a"}ms${result.cached ? " (cached)" : ""}`
              : (result.reason ?? undefined),
          );
        }
        return result;
      } catch (err) {
        const norm = logError(`status.queryServer(${stageId})`, err);
        if (
          serverStatusSeq[stageId] === seq &&
          get().stages.some((st) => st.stage_id === stageId)
        ) {
          const retryAfterRaw = norm.details?.retry_after_ms;
          const retryAfterMs =
            norm.code === "RATE_LIMITED" &&
            typeof retryAfterRaw === "number" &&
            Number.isFinite(retryAfterRaw) &&
            retryAfterRaw > 0
              ? retryAfterRaw
              : null;

          set((s) => ({
            serverStatusErrors: { ...s.serverStatusErrors, [stageId]: norm },
            ...(retryAfterMs != null
              ? {
                  serverStatusCooldownUntil: {
                    ...s.serverStatusCooldownUntil,
                    [stageId]: Date.now() + retryAfterMs,
                  },
                }
              : {}),
          }));
        }
        return null;
      } finally {
        if (serverStatusSeq[stageId] === seq) {
          set((s) => ({
            serverStatusChecking: {
              ...s.serverStatusChecking,
              [stageId]: false,
            },
          }));
        }
      }
    },

    ping: async () => {
      if (get().pendingActions.ping) return;
      setPending("ping", true);
      try {
        const res = await rpcPing();
        get().pushLog("info", "system.ping -> OK", JSON.stringify(res));
      } catch (err) {
        logError("system.ping", err);
      } finally {
        setPending("ping", false);
      }
    },

    restartSidecar: async () => {
      if (get().pendingActions.restart) return;
      setPending("restart", true);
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
        setPending("restart", false);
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
      if (get().pendingActions.inspect) return false;
      setPending("inspect", true);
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
        setPending("inspect", false);
      }
    },

    trustSource: async (params) => {
      if (get().pendingActions.trust) return false;
      setPending("trust", true);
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
        setPending("trust", false);
      }
    },

    planStage: async (stageId) => {
      const actionKey = `plan:${stageId}`;
      if (get().pendingActions[actionKey]) return null;
      setPending(actionKey, true);
      set((s) => ({
        planErrorsByStage: { ...s.planErrorsByStage, [stageId]: null },
      }));
      try {
        const res = await rpcPlanSync(stageId);
        if (!get().stages.some((st) => st.stage_id === stageId)) {
          return res;
        }
        set((s) => ({
          plansByStage: { ...s.plansByStage, [stageId]: res },
          planErrorsByStage: { ...s.planErrorsByStage, [stageId]: null },
        }));
        get().pushLog(
          "info",
          `sync.plan [${stageId}] ${res.current_version ?? "none"} -> ${res.target_version}`,
          `+${res.summary.add_count} ~${res.summary.update_count} -${res.summary.remove_count} (${res.summary.download_bytes} B)`,
        );
        return res;
      } catch (err) {
        const norm = logError(`sync.plan(${stageId})`, err);
        set((s) => ({
          planErrorsByStage: { ...s.planErrorsByStage, [stageId]: norm },
        }));
        return null;
      } finally {
        setPending(actionKey, false);
      }
    },

    saveOptionalSelections: async (stageId, selections) => {
      const actionKey = `opt:${stageId}`;
      if (get().pendingActions[actionKey]) return false;
      setPending(actionKey, true);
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
        const norm = logError(`sync.setOptionalSelections(${stageId})`, err);
        set((s) => ({
          planErrorsByStage: { ...s.planErrorsByStage, [stageId]: norm },
        }));
        return false;
      } finally {
        setPending(actionKey, false);
      }
    },

    applyStage: async (stageId, expectedVersion) => {
      const actionKey = `apply:${stageId}`;
      if (get().pendingActions[actionKey]) return false;
      setPending(actionKey, true);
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
        const norm = logError(`sync.apply(${stageId})`, err);
        set((s) => ({
          stages: s.stages.map((st) =>
            st.stage_id === stageId ? { ...st, last_error: norm } : st,
          ),
        }));
        return false;
      } finally {
        setPending(actionKey, false);
      }
    },

    cancelTask: async (taskId) => {
      const actionKey = `cancel:${taskId}`;
      if (get().pendingActions[actionKey]) return;
      setPending(actionKey, true);
      try {
        const res = await rpcCancelTask(taskId);
        get().pushLog(
          res.accepted ? "info" : "error",
          `task.cancel [${taskId}] accepted=${res.accepted} phase=${res.phase}`,
          res.reason ?? res.status,
        );
        await get().refreshState();
      } catch (err) {
        logError(`task.cancel(${taskId})`, err);
      } finally {
        setPending(actionKey, false);
      }
    },

    removeStage: async (stageId, deleteInstanceFiles) => {
      const actionKey = `remove:${stageId}`;
      if (get().pendingActions[actionKey]) return false;
      setPending(actionKey, true);
      try {
        const res = await rpcRemoveStage({
          stage_id: stageId,
          delete_instance_files: deleteInstanceFiles,
          delete_stage_cache: true,
        });
        // Bump generation tokens so any in-flight refresh/status probes for this stage_id are discarded
        nextRefreshGen(stageId);
        nextStatusGen(stageId);
        set((s) => {
          const nextPlans = { ...s.plansByStage };
          const nextPlanErrors = { ...s.planErrorsByStage };
          const nextPresentations = { ...s.stagePresentations };
          const nextErrors = { ...s.stageErrors };
          const nextRefreshing = { ...s.stageRefreshing };
          const nextServerStatus = { ...s.serverStatusByStage };
          const nextServerChecking = { ...s.serverStatusChecking };
          const nextServerErrors = { ...s.serverStatusErrors };
          const nextServerCooldown = { ...s.serverStatusCooldownUntil };
          const nextDismissed = { ...s.dismissedBannerKeys };
          delete nextPlans[stageId];
          delete nextPlanErrors[stageId];
          delete nextPresentations[stageId];
          delete nextErrors[stageId];
          delete nextRefreshing[stageId];
          delete nextServerStatus[stageId];
          delete nextServerChecking[stageId];
          delete nextServerErrors[stageId];
          delete nextServerCooldown[stageId];
          delete nextDismissed[stageId];

          const remaining = s.stages.filter((st) => st.stage_id !== stageId);
          const nextSelected =
            s.selectedStageId === stageId
              ? (remaining[0]?.stage_id ?? null)
              : s.selectedStageId;

          return {
            selectedStageId: nextSelected,
            plansByStage: nextPlans,
            planErrorsByStage: nextPlanErrors,
            stagePresentations: nextPresentations,
            stageErrors: nextErrors,
            stageRefreshing: nextRefreshing,
            serverStatusByStage: nextServerStatus,
            serverStatusChecking: nextServerChecking,
            serverStatusErrors: nextServerErrors,
            serverStatusCooldownUntil: nextServerCooldown,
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
        setPending(actionKey, false);
      }
    },

    fetchAuthStatus: async () => {
      try {
        const status = await authGetStatus();
        set({ authStatus: status });
        return status;
      } catch (err) {
        logError("auth_get_status", err);
        return null;
      }
    },

    loginPkce: async () => {
      if (get().pendingActions["auth:pkce"]) return false;
      setPending("auth:pkce", true);
      try {
        const status = await authLoginPkce();
        set({ authStatus: status });
        get().pushLog(
          "info",
          `auth_login_pkce -> ${status.active_account?.username ?? "OK"}`,
        );
        return status.logged_in;
      } catch (err) {
        logError("auth_login_pkce", err);
        await get().fetchAuthStatus();
        return false;
      } finally {
        setPending("auth:pkce", false);
      }
    },

    loginDeviceCode: async () => {
      if (get().pendingActions["auth:device"]) return null;
      setPending("auth:device", true);
      try {
        const prompt = await authLoginDeviceCode();
        await get().fetchAuthStatus();
        get().pushLog(
          "info",
          `auth_login_device_code -> code=${prompt.user_code}`,
          prompt.verification_uri,
        );
        return prompt;
      } catch (err) {
        logError("auth_login_device_code", err);
        await get().fetchAuthStatus();
        return null;
      } finally {
        setPending("auth:device", false);
      }
    },

    cancelLogin: async () => {
      try {
        const status = await authCancelLogin();
        set({ authStatus: status });
        get().pushLog("info", "auth_cancel_login -> cancelled");
      } catch (err) {
        logError("auth_cancel_login", err);
      }
    },

    logoutAuth: async () => {
      if (get().pendingActions["auth:logout"]) return false;
      setPending("auth:logout", true);
      try {
        const status = await authLogout();
        set({ authStatus: status });
        get().pushLog("info", "auth_logout -> signed out");
        return true;
      } catch (err) {
        logError("auth_logout", err);
        return false;
      } finally {
        setPending("auth:logout", false);
      }
    },

    launchStage: async (stageId, options) => {
      if (get().launchingStages[stageId]) return false;

      const currentAuth = get().authStatus ?? (await get().fetchAuthStatus());
      if (!currentAuth?.logged_in) {
        options?.onRequireLogin?.();
        return false;
      }

      set((s) => ({
        launchingStages: { ...s.launchingStages, [stageId]: true },
        launchErrorsByStage: { ...s.launchErrorsByStage, [stageId]: null },
      }));

      try {
        // Up to 3 attempts: ensures Java runtime and game installation sequentially if needed, then launches.
        for (let attempt = 0; attempt < 3; attempt++) {
          try {
            const summary = await gameLaunch({
              stage_id: stageId,
              join_server: true,
            });
            set((s) => ({
              runningGames: { ...s.runningGames, [stageId]: summary },
              launchErrorsByStage: {
                ...s.launchErrorsByStage,
                [stageId]: null,
              },
              stages: s.stages.map((st) =>
                st.stage_id === stageId ? { ...st, state: "RUNNING" } : st,
              ),
            }));
            get().pushLog(
              "info",
              `game_launch [${stageId}] -> RUNNING (pid=${summary.pid})`,
              summary.version_id,
            );
            return true;
          } catch (err) {
            const norm = normalizeRpcError(err);

            if (norm.code === "RUNTIME_NOT_READY") {
              get().pushLog(
                "info",
                `launch [${stageId}] 需要准备 Java 运行时，触发 runtime.ensureJava`,
              );
              const ensured = await rpcEnsureJava({ stage_id: stageId });
              if (!ensured.already_ready && ensured.task_id) {
                options?.onOpenTasks?.();
                await get().refreshState();
                const done = await waitForTaskCompletion(ensured.task_id);
                if (done.status !== "COMPLETED") {
                  if (done.error) {
                    set((s) => ({
                      launchErrorsByStage: {
                        ...s.launchErrorsByStage,
                        [stageId]: done.error,
                      },
                    }));
                  }
                  return false;
                }
              }
              continue;
            }

            if (norm.code === "GAME_NOT_INSTALLED") {
              get().pushLog(
                "info",
                `launch [${stageId}] 需要安装游戏核心，触发 install.ensure`,
              );
              const ensured = await rpcEnsureInstall({ stage_id: stageId });
              if (!ensured.already_installed && ensured.task_id) {
                options?.onOpenTasks?.();
                await get().refreshState();
                const done = await waitForTaskCompletion(ensured.task_id);
                if (done.status !== "COMPLETED") {
                  if (done.error) {
                    set((s) => ({
                      launchErrorsByStage: {
                        ...s.launchErrorsByStage,
                        [stageId]: done.error,
                      },
                    }));
                  }
                  return false;
                }
              }
              continue;
            }

            logError(`game_launch(${stageId})`, norm);
            set((s) => ({
              launchErrorsByStage: {
                ...s.launchErrorsByStage,
                [stageId]: norm,
              },
            }));

            if (
              norm.code === "AUTH_NOT_LOGGED_IN" ||
              norm.code === "AUTH_TOKEN_REFRESH_FAILED" ||
              norm.code === "AUTH_NOT_CONFIGURED"
            ) {
              await get().fetchAuthStatus();
              options?.onRequireLogin?.();
            }
            return false;
          }
        }
        return false;
      } catch (err) {
        const norm = logError(`launchStage(${stageId})`, err);
        set((s) => ({
          launchErrorsByStage: { ...s.launchErrorsByStage, [stageId]: norm },
        }));
        return false;
      } finally {
        set((s) => ({
          launchingStages: { ...s.launchingStages, [stageId]: false },
        }));
      }
    },

    terminateGame: async (stageId) => {
      const actionKey = `terminate:${stageId}`;
      if (get().pendingActions[actionKey]) return false;
      setPending(actionKey, true);
      try {
        const res = await gameTerminate(stageId);
        get().pushLog(
          "info",
          `game_terminate [${stageId}] pid=${res.pid} terminated=${res.terminated}`,
        );
        return res.terminated;
      } catch (err) {
        const norm = logError(`game_terminate(${stageId})`, err);
        set((s) => ({
          launchErrorsByStage: { ...s.launchErrorsByStage, [stageId]: norm },
        }));
        return false;
      } finally {
        setPending(actionKey, false);
      }
    },

    confirmClose: async () => {
      if (get().pendingActions.close) return;
      setPending("close", true);
      try {
        await confirmAppClose();
      } catch (err) {
        logError("app_confirm_close", err);
        setPending("close", false);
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
  return useSidecarStore((s) =>
    stageId ? (s.stageErrors[stageId] ?? null) : null,
  );
}

/** Fine-grained selector: subscribes to a single stage's SLP server status. */
export function useStageServerStatus(
  stageId: string | null | undefined,
): ServerStatusResult | undefined {
  return useSidecarStore((s) =>
    stageId ? s.serverStatusByStage[stageId] : undefined,
  );
}

/** Fine-grained selector: subscribes to whether SLP query is active for a single `stage_id`. */
export function useStageServerStatusChecking(
  stageId: string | null | undefined,
): boolean {
  return useSidecarStore((s) =>
    stageId ? Boolean(s.serverStatusChecking[stageId]) : false,
  );
}

/** Fine-grained selector: subscribes to the local force-refresh cooldown deadline for a `stage_id`. */
export function useStageServerStatusCooldown(
  stageId: string | null | undefined,
): number {
  return useSidecarStore((s) =>
    stageId ? (s.serverStatusCooldownUntil[stageId] ?? 0) : 0,
  );
}

/** Fine-grained selector: subscribes to the latest SLP query error for a `stage_id`. */
export function useStageServerStatusError(
  stageId: string | null | undefined,
): RpcError | null {
  return useSidecarStore((s) =>
    stageId ? (s.serverStatusErrors[stageId] ?? null) : null,
  );
}
