import {
  AlertOctagon,
  BookOpen,
  Code2,
  Download,
  ExternalLink,
  Globe,
  Loader2,
  MessageCircle,
  MessageSquareText,
  MessagesSquare,
  Pin,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  SlidersHorizontal,
  Square,
  Terminal,
  Trash2,
  Tv,
  WifiOff,
  X,
} from "lucide-react";
import { useMemo, type ComponentType } from "react";
import { openExternalUrl } from "../lib/tauriApi";
import {
  useSidecarStore,
  useStageActiveTask,
  useStageById,
  useStageError,
  useStagePresentation,
} from "../store/sidecarStore";
import type { StageAnnouncement, StageLink, StageSummary } from "../types/ipc";
import { isSecurityErrorCode, resolveErrorMessage } from "../utils/errorMessages";
import { formatDateLabel } from "../utils/format";
import { resolveStageTheme } from "../utils/themeColor";
import { ErrorNotice } from "./ErrorNotice";
import { SanitizedMarkdown } from "./SanitizedMarkdown";
import { ServerStatusBadge } from "./ServerStatusBadge";
import { StageBackground } from "./StageBackground";
import { StageLogo } from "./StageLogo";

interface StageViewProps {
  onOpenAddSource: () => void;
  onOpenAuth: () => void;
  onOpenPlan: (stageId: string) => void;
  onOpenRemove: (stage: StageSummary) => void;
  onOpenTasks: () => void;
  onOpenDiagnostics: () => void;
}

const LINK_ICON_MAP: Record<string, ComponentType<{ className?: string }>> = {
  website: Globe,
  discord: MessageCircle,
  qq: MessagesSquare,
  github: Code2,
  wiki: BookOpen,
  bilibili: Tv,
  forum: MessageSquareText,
  other: ExternalLink,
};

function LinkPill({ link }: { link: StageLink }) {
  const Icon = LINK_ICON_MAP[link.icon] ?? ExternalLink;
  const handleClick = () => {
    void openExternalUrl(link.url).catch(() => {
      // Rust guard rejects non-https URLs cleanly
    });
  };

  return (
    <button
      type="button"
      title={link.url}
      onClick={handleClick}
      className="inline-flex items-center gap-1.5 rounded-full border border-white/12 bg-black/45 px-3 py-1.5 text-xs font-medium text-zinc-200 transition-colors hover:border-white/25 hover:bg-white/12 hover:text-white"
    >
      <Icon className="h-3.5 w-3.5 text-zinc-400" />
      <span>{link.label}</span>
    </button>
  );
}

function AnnouncementEntry({ item }: { item: StageAnnouncement }) {
  return (
    <article className="rounded-lg border border-white/[0.07] bg-white/[0.03] px-3.5 py-3 space-y-1.5">
      <div className="flex flex-wrap items-center gap-2">
        {item.pinned && (
          <span
            className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-[10px] font-semibold"
            style={{
              backgroundColor: "rgba(var(--stage-accent-rgb), 0.18)",
              color: "var(--stage-accent)",
            }}
          >
            <Pin className="h-2.5 w-2.5" />
            置顶
          </span>
        )}
        <h3 className="text-[13px] font-semibold text-zinc-100 leading-snug">
          {item.title}
        </h3>
        {item.date && (
          <span className="ml-auto text-[11px] text-zinc-500">
            {formatDateLabel(item.date)}
          </span>
        )}
      </div>
      <SanitizedMarkdown content={item.body_markdown} />
    </article>
  );
}

function StageActionBar({
  stage,
  onOpenAuth,
  onOpenPlan,
  onOpenRemove,
  onOpenTasks,
  onOpenDiagnostics,
}: {
  stage: StageSummary;
  onOpenAuth: () => void;
  onOpenPlan: (stageId: string) => void;
  onOpenRemove: (stage: StageSummary) => void;
  onOpenTasks: () => void;
  onOpenDiagnostics: () => void;
}) {
  const activeTask = useStageActiveTask(stage.stage_id);
  const runningGame = useSidecarStore(
    (s) => s.runningGames[stage.stage_id] ?? null,
  );
  const isLaunching = useSidecarStore((s) =>
    Boolean(s.launchingStages[stage.stage_id]),
  );
  const isTerminating = useSidecarStore((s) =>
    Boolean(s.pendingActions[`terminate:${stage.stage_id}`]),
  );
  const launchError = useSidecarStore(
    (s) => s.launchErrorsByStage[stage.stage_id] ?? null,
  );
  const isRefreshing = useSidecarStore(
    (s) => Boolean(s.stageRefreshing[stage.stage_id]),
  );
  const isApplying = useSidecarStore(
    (s) => Boolean(s.pendingActions[`apply:${stage.stage_id}`]),
  );
  const isPlanning = useSidecarStore(
    (s) => Boolean(s.pendingActions[`plan:${stage.stage_id}`]),
  );
  const isReady = useSidecarStore((s) => s.lifecycle?.state === "READY");
  const applyStage = useSidecarStore((s) => s.applyStage);
  const launchStage = useSidecarStore((s) => s.launchStage);
  const terminateGame = useSidecarStore((s) => s.terminateGame);
  const refreshStage = useSidecarStore((s) => s.refreshStage);
  const planStage = useSidecarStore((s) => s.planStage);

  const isRunning =
    Boolean(runningGame && runningGame.state === "RUNNING") ||
    stage.state === "RUNNING";
  const isSyncing =
    !isRunning && (stage.state === "SYNCING" || Boolean(activeTask));
  const isSynced = Boolean(stage.last_synced_version);
  const isError = stage.state === "ERROR" && !isSyncing && !isRunning;
  const lastError = stage.last_error;
  const displayError = launchError ?? lastError;
  const displayErrorInfo = displayError
    ? resolveErrorMessage(displayError)
    : null;

  const progressPct = activeTask
    ? activeTask.bytes_total && activeTask.bytes_total > 0
      ? Math.min(
          100,
          Math.round((activeTask.bytes_done / activeTask.bytes_total) * 100),
        )
      : activeTask.total > 0
        ? Math.min(
            100,
            Math.round((activeTask.completed / activeTask.total) * 100),
          )
        : 0
    : 0;

  let syncLabel = isSynced ? "同步更新" : "立即同步";
  if (isApplying) {
    syncLabel = "提交任务…";
  } else if (activeTask) {
    if (activeTask.status === "QUEUED") {
      syncLabel = `排队中 #${activeTask.queue_position ?? "?"}`;
    } else if (activeTask.status === "CANCELLING") {
      syncLabel = "正在取消…";
    } else {
      syncLabel = `${activeTask.type === "runtime" ? "准备 Java" : activeTask.type === "install" ? "安装核心" : "同步中"} ${progressPct}%`;
    }
  } else if (isSyncing) {
    syncLabel = "同步中…";
  } else if (isError && lastError?.retryable) {
    syncLabel = "重试同步";
  }

  const handleSyncClick = () => {
    if (isSyncing) {
      onOpenTasks();
      return;
    }
    void applyStage(stage.stage_id);
  };

  const handleLaunchClick = () => {
    void launchStage(stage.stage_id, {
      onRequireLogin: onOpenAuth,
      onOpenTasks,
    });
  };

  const handleReplanFromStale = () => {
    void planStage(stage.stage_id);
    onOpenPlan(stage.stage_id);
  };

  return (
    <div className="relative z-20 flex shrink-0 flex-wrap items-center gap-3 border-t border-white/10 bg-[#0A0D13]/92 px-6 py-3.5">
      {/* Secondary actions (fixed layout — immutable by server stage.json) */}
      <div className="flex flex-wrap items-center gap-2">
        {isSynced && !isSyncing && !isRunning && (
          <button
            type="button"
            disabled={!isReady || isApplying || isLaunching}
            onClick={handleSyncClick}
            className="inline-flex items-center gap-1.5 rounded-lg border border-white/12 bg-white/[0.05] px-3 py-2 text-xs font-medium text-zinc-200 transition-colors hover:border-white/20 hover:bg-white/10 disabled:cursor-not-allowed disabled:opacity-40"
          >
            <Download className="h-3.5 w-3.5" />
            <span>{isApplying ? "提交中…" : "同步更新"}</span>
          </button>
        )}

        <button
          type="button"
          disabled={!isReady || isRunning}
          onClick={() => onOpenPlan(stage.stage_id)}
          className="inline-flex items-center gap-1.5 rounded-lg border border-white/12 bg-white/[0.05] px-3 py-2 text-xs font-medium text-zinc-200 transition-colors hover:border-white/20 hover:bg-white/10 disabled:cursor-not-allowed disabled:opacity-40"
        >
          <SlidersHorizontal className="h-3.5 w-3.5" />
          <span>演练与可选包</span>
        </button>

        <button
          type="button"
          disabled={!isReady || isRefreshing}
          onClick={() => void refreshStage(stage.stage_id, "force")}
          className="inline-flex items-center gap-1.5 rounded-lg border border-white/12 bg-white/[0.05] px-3 py-2 text-xs font-medium text-zinc-200 transition-colors hover:border-white/20 hover:bg-white/10 disabled:cursor-not-allowed disabled:opacity-40"
        >
          <RefreshCw
            className={`h-3.5 w-3.5 ${isRefreshing ? "animate-spin" : ""}`}
          />
          <span>{isRefreshing ? "刷新中…" : "刷新舞台"}</span>
        </button>

        <button
          type="button"
          disabled={!isReady || isSyncing || isRunning || isLaunching}
          onClick={() => onOpenRemove(stage)}
          className="inline-flex items-center gap-1.5 rounded-lg border border-red-500/25 bg-red-500/[0.07] px-3 py-2 text-xs font-medium text-red-200 transition-colors hover:border-red-500/40 hover:bg-red-500/15 disabled:cursor-not-allowed disabled:opacity-40"
        >
          <Trash2 className="h-3.5 w-3.5" />
          <span>移除源</span>
        </button>
      </div>

      {/* Live status hint / structured sync or launch error closure */}
      <div className="flex min-w-0 flex-1 items-center justify-end gap-2 px-2 text-right text-xs">
        {isRunning ? (
          <span className="inline-flex items-center gap-1.5 truncate text-emerald-300">
            <span className="h-2 w-2 rounded-full bg-emerald-400 animate-pulse" />
            <span>
              游戏运行中
              {runningGame?.pid ? ` · PID ${runningGame.pid}` : ""}
            </span>
          </span>
        ) : activeTask ? (
          <span className="inline-block max-w-full truncate text-zinc-300">
            {activeTask.status === "QUEUED"
              ? `等待并发槽位 · 队列第 ${activeTask.queue_position ?? "?"} 位`
              : `${activeTask.phase}${activeTask.current_item ? ` · ${activeTask.current_item}` : ""}`}
          </span>
        ) : displayError && displayErrorInfo ? (
          <div className="flex min-w-0 items-center justify-end gap-2">
            <span
              className={`truncate ${
                displayErrorInfo.severity === "info"
                  ? "text-sky-300"
                  : displayErrorInfo.severity === "warning"
                    ? "text-amber-300"
                    : "text-red-300"
              }`}
              title={`[${displayError.code}] ${displayErrorInfo.guidance}\n${displayError.message}`}
            >
              {displayErrorInfo.title}
            </span>

            {displayError.code === "OPTIONAL_SELECTION_REQUIRED" && (
              <button
                type="button"
                disabled={!isReady}
                onClick={() => onOpenPlan(stage.stage_id)}
                className="shrink-0 rounded-md border border-sky-400/40 bg-sky-500/15 px-2.5 py-1 text-[11px] font-medium text-sky-200 hover:bg-sky-500/25 disabled:opacity-40"
              >
                配置可选包
              </button>
            )}

            {displayError.code === "PLAN_STALE" && (
              <button
                type="button"
                disabled={!isReady || isPlanning}
                onClick={handleReplanFromStale}
                className="shrink-0 rounded-md border border-amber-400/40 bg-amber-500/15 px-2.5 py-1 text-[11px] font-medium text-amber-200 hover:bg-amber-500/25 disabled:opacity-40"
              >
                {isPlanning ? "演练中…" : "重新演练"}
              </button>
            )}

            {isSecurityErrorCode(displayError.code) && (
              <button
                type="button"
                onClick={onOpenDiagnostics}
                className="shrink-0 rounded-md border border-red-400/40 bg-red-500/15 px-2.5 py-1 text-[11px] font-medium text-red-200 hover:bg-red-500/25"
              >
                查看诊断日志
              </button>
            )}
          </div>
        ) : (
          <span className="text-zinc-500">
            {stage.last_synced_version
              ? `当前实例版本 v${stage.last_synced_version}`
              : "尚未同步游戏整合包"}
          </span>
        )}
      </div>

      {/* Primary CTA: Running (status + terminate) | Synced (Launch) | Unsynced/Syncing (Sync) */}
      {isRunning ? (
        <div className="flex items-center gap-2">
          <span className="inline-flex min-w-[96px] items-center justify-center gap-1.5 rounded-lg border border-emerald-500/35 bg-emerald-500/15 px-3.5 py-2.5 text-sm font-semibold text-emerald-200">
            <span className="h-2 w-2 rounded-full bg-emerald-400 animate-pulse" />
            <span>运行中</span>
          </span>
          <button
            type="button"
            disabled={isTerminating}
            onClick={() => void terminateGame(stage.stage_id)}
            className="inline-flex items-center justify-center gap-1.5 rounded-lg border border-red-500/40 bg-red-600/85 px-4 py-2.5 text-sm font-semibold text-white transition-colors hover:bg-red-500 disabled:cursor-not-allowed disabled:opacity-45"
          >
            <Square className="h-3.5 w-3.5 fill-current" />
            <span>{isTerminating ? "结束中…" : "结束进程"}</span>
          </button>
        </div>
      ) : isSynced && !isSyncing ? (
        <button
          type="button"
          disabled={!isReady || isLaunching || isApplying}
          onClick={handleLaunchClick}
          className="relative inline-flex min-w-[148px] items-center justify-center gap-2 overflow-hidden rounded-lg px-5 py-2.5 text-sm font-semibold tracking-wide transition-opacity hover:opacity-95 disabled:cursor-not-allowed disabled:opacity-45"
          style={{
            backgroundColor: "var(--stage-accent, #4F8EF7)",
            color: "var(--stage-accent-fg, #090C10)",
          }}
        >
          {isLaunching ? (
            <Loader2 className="relative z-10 h-4 w-4 animate-spin" />
          ) : (
            <Play className="relative z-10 h-4 w-4 fill-current" />
          )}
          <span className="relative z-10">
            {isLaunching ? "准备启动…" : "开始游戏"}
          </span>
        </button>
      ) : (
        <button
          type="button"
          disabled={!isReady || isApplying}
          onClick={handleSyncClick}
          className="relative inline-flex min-w-[148px] items-center justify-center gap-2 overflow-hidden rounded-lg px-5 py-2.5 text-sm font-semibold tracking-wide transition-opacity hover:opacity-95 disabled:cursor-not-allowed disabled:opacity-45"
          style={{
            backgroundColor: isError
              ? "#DC2626"
              : "var(--stage-accent, #4F8EF7)",
            color: isError ? "#FFFFFF" : "var(--stage-accent-fg, #090C10)",
          }}
        >
          {activeTask && activeTask.status === "RUNNING" && (
            <span
              className="pointer-events-none absolute inset-y-0 left-0 bg-black/20 transition-all"
              style={{ width: `${progressPct}%` }}
            />
          )}
          <Download className="relative z-10 h-4 w-4" />
          <span className="relative z-10">{syncLabel}</span>
        </button>
      )}
    </div>
  );
}

export function StageView({
  onOpenAddSource,
  onOpenAuth,
  onOpenPlan,
  onOpenRemove,
  onOpenTasks,
  onOpenDiagnostics,
}: StageViewProps) {
  const lifecycle = useSidecarStore((s) => s.lifecycle);
  const hasHydratedState = useSidecarStore((s) => s.hasHydratedState);
  const selectedStageId = useSidecarStore((s) => s.selectedStageId);
  const stage = useStageById(selectedStageId);
  const presentationResult = useStagePresentation(selectedStageId);
  const stageError = useStageError(selectedStageId);
  const isStageRefreshing = useSidecarStore((s) =>
    selectedStageId ? Boolean(s.stageRefreshing[selectedStageId]) : false,
  );
  const isRestartingReq = useSidecarStore((s) =>
    Boolean(s.pendingActions.restart),
  );
  const dismissedKey = useSidecarStore((s) =>
    selectedStageId ? s.dismissedBannerKeys[selectedStageId] : undefined,
  );
  const dismissStageBanner = useSidecarStore((s) => s.dismissStageBanner);
  const refreshStage = useSidecarStore((s) => s.refreshStage);
  const restartSidecar = useSidecarStore((s) => s.restartSidecar);

  const isReady = lifecycle?.state === "READY";

  const theme = useMemo(
    () =>
      resolveStageTheme(
        presentationResult?.presentation.theme_color ??
          stage?.stage_theme_color ??
          null,
      ),
    [presentationResult?.presentation.theme_color, stage?.stage_theme_color],
  );

  const sortedAnnouncements = useMemo(() => {
    const list = presentationResult?.presentation.announcements ?? [];
    return [...list].sort((a, b) => {
      if (a.pinned === b.pinned) return 0;
      return a.pinned ? -1 : 1;
    });
  }, [presentationResult?.presentation.announcements]);

  // 1. CRASHED recovery card
  if (lifecycle?.state === "CRASHED") {
    return (
      <main
        className="relative flex flex-1 flex-col items-center justify-center overflow-hidden bg-[#090C11] px-6 text-center"
        style={theme.cssVariables}
      >
        <div className="w-full max-w-md space-y-4 rounded-xl border border-red-500/35 bg-[#10141D] p-6 shadow-2xl">
          <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-xl border border-red-500/35 bg-red-500/15 text-red-300">
            <AlertOctagon className="h-6 w-6" />
          </div>
          <div className="space-y-1.5">
            <h1 className="text-base font-semibold text-white">
              Java 侧车已意外停止
            </h1>
            <p className="text-xs leading-relaxed text-zinc-400">
              自动重启已达到上限（{lifecycle.restart_count}/
              {lifecycle.max_restarts}）。请查看诊断日志排查原因，或尝试手动重启侧车。
            </p>
          </div>
          {lifecycle.last_error && (
            <div className="rounded-lg border border-white/10 bg-black/45 px-3 py-2 text-left font-mono text-[11px] text-red-200 break-words select-text">
              {lifecycle.last_error}
            </div>
          )}
          <div className="flex flex-wrap items-center justify-center gap-2.5 pt-1">
            <button
              type="button"
              disabled={isRestartingReq}
              onClick={() => void restartSidecar()}
              className="inline-flex items-center gap-1.5 rounded-lg bg-amber-500 px-4 py-2 text-xs font-semibold text-zinc-950 hover:bg-amber-400 disabled:opacity-45"
            >
              <RotateCcw
                className={`h-3.5 w-3.5 ${isRestartingReq ? "animate-spin" : ""}`}
              />
              <span>{isRestartingReq ? "正在重启侧车…" : "重启侧车"}</span>
            </button>
            <button
              type="button"
              onClick={onOpenDiagnostics}
              className="inline-flex items-center gap-1.5 rounded-lg border border-white/15 bg-white/[0.06] px-4 py-2 text-xs font-medium text-zinc-200 hover:bg-white/12"
            >
              <Terminal className="h-3.5 w-3.5" />
              <span>查看日志</span>
            </button>
          </div>
        </div>
      </main>
    );
  }

  // 2. STARTING / pre-hydration loading state (prevents flashing empty stage before first system.getState)
  const isBootLoading =
    !hasHydratedState &&
    (!lifecycle ||
      lifecycle.state === "STARTING" ||
      lifecycle.state === "STOPPED" ||
      lifecycle.state === "RESTARTING" ||
      lifecycle.state === "READY");

  if (isBootLoading) {
    return (
      <main
        className="relative flex flex-1 flex-col items-center justify-center overflow-hidden bg-[#090C11] px-6 text-center"
        style={theme.cssVariables}
      >
        <div
          className="pointer-events-none absolute inset-0"
          style={{
            backgroundImage: `radial-gradient(ellipse 55% 45% at 50% 45%, rgba(${theme.accentRgb}, 0.14), transparent 70%)`,
          }}
        />
        <div className="relative z-10 flex flex-col items-center space-y-3">
          <Loader2
            className="h-7 w-7 animate-spin"
            style={{ color: theme.accent }}
          />
          <div className="space-y-1">
            <p className="text-sm font-medium text-zinc-200">
              {lifecycle?.state === "RESTARTING"
                ? "正在重新连接 Java 侧车…"
                : "正在启动 Java 侧车并加载舞台…"}
            </p>
            <p className="text-xs text-zinc-500">
              正在同步本地订阅源与签名缓存状态
            </p>
          </div>
        </div>
      </main>
    );
  }

  // 3. Genuine empty stage after initial state hydration
  if (!stage) {
    return (
      <main
        className="relative flex flex-1 flex-col items-center justify-center overflow-hidden bg-[#090C11] px-6 text-center"
        style={theme.cssVariables}
      >
        <div
          className="pointer-events-none absolute inset-0"
          style={{
            backgroundImage: `radial-gradient(ellipse 60% 50% at 50% 42%, rgba(${theme.accentRgb}, 0.16), transparent 70%)`,
          }}
        />
        <div className="relative z-10 max-w-md space-y-5">
          <div className="mx-auto flex h-14 w-14 items-center justify-center rounded-2xl border border-white/12 bg-white/[0.04]">
            <span
              className="h-5 w-5 rounded-md"
              style={{ backgroundColor: theme.accent }}
            />
          </div>
          <div className="space-y-2">
            <h1 className="text-xl font-semibold tracking-tight text-zinc-100">
              尚未添加服务器源
            </h1>
            <p className="text-xs leading-relaxed text-zinc-400">
              订阅由 Ed25519 签名的 Chiffon 更新源后，将在此呈现该服务器的专属舞台、公告与整合包同步控制。
            </p>
          </div>
          <button
            type="button"
            disabled={!isReady}
            onClick={onOpenAddSource}
            className="inline-flex items-center gap-2 rounded-lg px-5 py-2.5 text-sm font-semibold transition-opacity hover:opacity-95 disabled:cursor-not-allowed disabled:opacity-45"
            style={{
              backgroundColor: theme.accent,
              color: theme.accentForeground,
            }}
          >
            <Plus className="h-4 w-4" />
            <span>添加首个服务器源</span>
          </button>
        </div>
      </main>
    );
  }

  const title =
    presentationResult?.title?.trim() ||
    presentationResult?.display_name?.trim() ||
    stage.display_name;
  const subtitle =
    presentationResult?.subtitle?.trim() ||
    presentationResult?.server_address?.trim() ||
    presentationResult?.quick_play_address?.trim() ||
    stage.pack_id;

  const isStaleOffline = presentationResult?.status === "STALE_OFFLINE";
  const isUncachedNetworkError =
    !presentationResult && stageError?.code === "NETWORK_ERROR";

  const staleBannerKey = isStaleOffline
    ? `stale:${presentationResult.fetched_at ?? ""}:${presentationResult.refresh_error?.code ?? ""}`
    : null;
  const errorBannerKey =
    stageError && !isUncachedNetworkError
      ? `err:${stageError.code}:${stageError.message}`
      : null;

  const showErrorBanner = Boolean(
    stageError && errorBannerKey && dismissedKey !== errorBannerKey,
  );
  const showStaleBanner = Boolean(
    !showErrorBanner &&
      isStaleOffline &&
      staleBannerKey &&
      dismissedKey !== staleBannerKey,
  );

  return (
    <main
      className="relative flex flex-1 flex-col overflow-hidden bg-[#090C11]"
      style={theme.cssVariables}
    >
      {/* Slot 1: Verified background slideshow + static dark scrims (no flicker during background conditional refresh) */}
      <StageBackground
        stageId={stage.stage_id}
        backgrounds={presentationResult?.presentation.backgrounds ?? []}
        intervalMs={
          presentationResult?.presentation.background_interval_ms ?? 8000
        }
        accentRgb={theme.accentRgb}
      />

      {/* Top dismissible error / security warning banner */}
      {showErrorBanner && stageError && errorBannerKey && (
        <div className="relative z-20 mx-6 mt-4">
          <ErrorNotice
            error={stageError}
            variant="banner"
            cachePreservedHint={Boolean(presentationResult)}
            onRetry={
              stageError.retryable
                ? () => void refreshStage(stage.stage_id, "force")
                : undefined
            }
            retryDisabled={!isReady || isStageRefreshing}
            onOpenDiagnostics={onOpenDiagnostics}
            onDismiss={() => dismissStageBanner(stage.stage_id, errorBannerKey)}
          />
        </div>
      )}

      {/* Top dismissible amber STALE_OFFLINE banner (preserves cached stage) */}
      {showStaleBanner && presentationResult && staleBannerKey && (
        <div
          role="status"
          className="relative z-20 mx-6 mt-4 flex items-center gap-2.5 rounded-lg border border-amber-500/35 bg-amber-950/75 px-3.5 py-2 text-xs text-amber-100"
        >
          <WifiOff className="h-4 w-4 shrink-0 text-amber-300" />
          <div className="min-w-0 flex-1">
            <span className="font-semibold">当前处于离线缓存模式</span>
            <span className="mx-1.5 opacity-50">·</span>
            <span className="opacity-90">
              无法连接远端更新源，正展示上一次校验通过的本地舞台缓存。
            </span>
          </div>
          <button
            type="button"
            disabled={!isReady || isStageRefreshing}
            onClick={() => void refreshStage(stage.stage_id, "force")}
            className="shrink-0 rounded border border-white/15 bg-white/10 px-2.5 py-0.5 text-[11px] font-medium hover:bg-white/15 disabled:opacity-45"
          >
            重试
          </button>
          <button
            type="button"
            onClick={() => dismissStageBanner(stage.stage_id, staleBannerKey)}
            aria-label="关闭离线提示"
            className="shrink-0 rounded p-0.5 opacity-75 hover:bg-white/10 hover:opacity-100"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {/* Main 5-slot canvas (Slots 2, 3, 4) */}
      <div className="relative z-10 flex min-h-0 flex-1 flex-col justify-between gap-5 px-7 pt-7 pb-5">
        {/* Slot 2: Logo + Title + Subtitle + Version badges + Optional ServerStatusBadge */}
        <section className="flex flex-wrap items-start gap-4">
          <StageLogo
            localPath={presentationResult?.presentation.logo?.local_path}
            name={title}
            themeColor={theme.accent}
            size="lg"
          />
          <div className="min-w-0 flex-1 space-y-1.5">
            <div className="flex flex-wrap items-center gap-2.5">
              <h1 className="text-2xl font-bold tracking-tight text-white drop-shadow-sm">
                {title}
              </h1>
              {presentationResult?.revision != null && (
                <span className="rounded border border-white/12 bg-black/40 px-1.5 py-0.5 font-mono text-[10px] text-zinc-400">
                  rev.{presentationResult.revision}
                </span>
              )}
              {isStageRefreshing && presentationResult && (
                <span
                  className="inline-flex items-center text-zinc-400"
                  title="正在后台检查舞台更新…"
                >
                  <RefreshCw className="h-3.5 w-3.5 animate-spin" />
                </span>
              )}
            </div>
            <p className="truncate text-xs text-zinc-300/85">{subtitle}</p>
            <div className="flex flex-wrap items-center gap-1.5 pt-1 text-[11px]">
              {stage.mc_version && (
                <span className="rounded-md border border-white/12 bg-black/45 px-2 py-0.5 text-zinc-200">
                  MC {stage.mc_version}
                </span>
              )}
              {stage.loader && (
                <span className="rounded-md border border-white/12 bg-black/45 px-2 py-0.5 text-zinc-200">
                  {stage.loader}
                  {stage.loader_version ? ` ${stage.loader_version}` : ""}
                </span>
              )}
              <span
                className="rounded-md border px-2 py-0.5 font-medium"
                style={{
                  borderColor: `rgba(${theme.accentRgb}, 0.4)`,
                  backgroundColor: `rgba(${theme.accentRgb}, 0.14)`,
                  color: theme.accent,
                }}
              >
                {stage.last_synced_version
                  ? `已同步 v${stage.last_synced_version}`
                  : "未同步"}
              </span>
              {stage.last_known_version &&
                stage.last_known_version !== stage.last_synced_version && (
                  <span className="rounded-md border border-sky-400/35 bg-sky-500/15 px-2 py-0.5 text-sky-200">
                    远端 v{stage.last_known_version}
                  </span>
                )}
              <ServerStatusBadge
                stageId={stage.stage_id}
                serverAddress={presentationResult?.server_address}
              />
            </div>
          </div>
        </section>

        {/* Middle/Lower content row: inline first-time NETWORK_ERROR retry card OR Slot 3 + Slot 4 */}
        <section className="flex min-h-0 flex-1 flex-col justify-end gap-3.5">
          {isUncachedNetworkError && stageError ? (
            <div className="w-full max-w-xl">
              <ErrorNotice
                error={stageError}
                variant="card"
                onRetry={() => void refreshStage(stage.stage_id, "force")}
                retryLabel={isStageRefreshing ? "重试中…" : "重新加载舞台"}
                retryDisabled={!isReady || isStageRefreshing}
                onOpenDiagnostics={onOpenDiagnostics}
              />
            </div>
          ) : (
            <>
              {/* Slot 3: Internally scrollable Announcements card */}
              <div className="flex max-h-[340px] w-full max-w-2xl flex-col overflow-hidden rounded-xl border border-white/10 bg-[#0C1018]/82 shadow-xl">
                <div className="flex shrink-0 items-center justify-between border-b border-white/[0.08] px-4 py-2.5">
                  <div className="flex items-center gap-2">
                    <span
                      className="h-3 w-1 rounded-full"
                      style={{ backgroundColor: theme.accent }}
                    />
                    <h2 className="text-xs font-semibold tracking-wider text-zinc-200">
                      服务器公告
                    </h2>
                  </div>
                  {presentationResult?.announcements_source ===
                    "RELEASE_CHANGELOG" && (
                    <span className="rounded-full border border-white/12 bg-white/[0.06] px-2.5 py-0.5 text-[10px] font-medium text-zinc-300">
                      来自版本更新日志
                    </span>
                  )}
                </div>

                <div className="flex-1 space-y-2.5 overflow-y-auto p-3.5 select-text">
                  {sortedAnnouncements.length === 0 ? (
                    <p className="py-6 text-center text-xs text-zinc-500">
                      暂无服务器公告
                    </p>
                  ) : (
                    sortedAnnouncements.map((item) => (
                      <AnnouncementEntry key={item.id} item={item} />
                    ))
                  )}
                </div>
              </div>

              {/* Slot 4: External link pills */}
              {presentationResult &&
                presentationResult.presentation.links.length > 0 && (
                  <div className="flex flex-wrap items-center gap-2">
                    {presentationResult.presentation.links.map((link, idx) => (
                      <LinkPill key={`${link.url}-${idx}`} link={link} />
                    ))}
                  </div>
                )}
            </>
          )}
        </section>
      </div>

      {/* Slot 5: Fixed immutable bottom action bar */}
      <StageActionBar
        stage={stage}
        onOpenAuth={onOpenAuth}
        onOpenPlan={onOpenPlan}
        onOpenRemove={onOpenRemove}
        onOpenTasks={onOpenTasks}
        onOpenDiagnostics={onOpenDiagnostics}
      />
    </main>
  );
}
